package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.common.InsecureTls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * DeepSeek API 客户端（OpenAI 兼容 {@code chat/completions}，流式）。
 *
 * <p>负责向 DeepSeek 发起真实模型调用，逐条解析上游 SSE 增量并通过回调下发：
 * reasoning_content（思考内容）、content（正文）与 tool_calls（工具调用，
 * 流式期间按 index 累积，流结束后逐个回调）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeepSeekClient {

    private final ObjectMapper objectMapper;

    /** 供读取「是否跳过模型 API 证书校验」的配置。 */
    private final HarnessProperties harnessProperties;

    /**
     * 模型调用专用的 HttpClient，在 {@link #initHttpClient()} 里初始化。
     *
     * <p>不用字段直接赋值，是因为它要依赖注入进来的配置（是否跳过证书校验）：
     * 字段初始化时 {@code harnessProperties} 尚未由构造器赋值。
     */
    private HttpClient httpClient;

    /**
     * 初始化 HttpClient（在依赖注入完成后执行）。
     *
     * <p>空闲连接保活时间由 JVM 启动参数 {@code -Djdk.httpclient.keepalive.timeout=15} 配置
     * （桌面端见 {@code desktop/lib/backend.js}，Server 模式见 pom 的 spring-boot 插件 jvmArguments）：
     * 模型网关/代理对空闲连接的回收往往更早，过长保活会让池中缓存对端已静默关闭（RST/丢弃）的
     * 死连接，下次复用即触发 Connection reset。该属性由 JDK 的 HttpClient 在类初始化时读取，
     * 因此不能在此处按实例临时设置（构建完再设置对已初始化的实现无效）。
     *
     * <p><b>关于 TLS 校验</b>：默认严格校验证书链与主机名。
     * 内网自建端点常用自签证书或直接 IP + HTTPS，会报
     * {@code No subject alternative names matching IP address x.x.x.x found}。
     * 此时可通过 {@code HARNESS_LLM_INSECURE_SKIP_VERIFY=true} 关闭校验。
     */
    @PostConstruct
    void initHttpClient() {
        boolean insecure = harnessProperties != null && harnessProperties.isLlmInsecureSkipVerify();
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
        if (insecure) {
            // 统一在 InsecureTls 里实现，图片识别用的是同一套逻辑
            InsecureTls.applyTrustAll(builder, "模型 API");
        }
        this.httpClient = builder.build();
    }

    /** 模型调用的最大尝试次数（含首次）：覆盖连接类 IOException 与 429/5xx 可恢复状态。 */
    private static final int MAX_ATTEMPTS = 3;

    /** 退避基数（毫秒）：第 n 次失败后的等待为 base * 2^(n-1)，再加抖动。 */
    private static final long RETRY_BASE_DELAY_MS = 1_000L;

    /** 单次退避等待上限（毫秒）：避免上游给出过大的 Retry-After 时把请求挂死。 */
    private static final long RETRY_MAX_DELAY_MS = 20_000L;

    /**
     * 「等待响应头超时」的最大重试次数（不含首次）。
     *
     * <p>这类超时的成因绝大多数是死连接（连接池里已被网关静默半关闭，或中间层挂住），
     * 而不是模型真的算了很久——此时上游根本没收到可用请求，换一条连接重试通常立即成功，
     * 故值得重试；但次数必须有界，不能让用户在一次失败上反复等待。
     */
    private static final int HEADER_TIMEOUT_MAX_RETRIES = 2;

    /**
     * 「等待响应头」阶段的总耗时预算（毫秒）：该阶段累计等待超过此预算即放弃重试。
     *
     * <p>它约束最坏情况下的用户等待：即便 {@code deepseek.timeout-seconds} 被调得很大，
     * 也不会出现「重试次数 × 单次超时」把一次对话拖成十几分钟。
     */
    private static final long HEADER_WAIT_BUDGET_MS = 300_000L;

    /**
     * 模型调用专用的 HttpClient。
     *
     * <p>空闲连接保活时间由 JVM 启动参数 {@code -Djdk.httpclient.keepalive.timeout=15} 配置
     * （桌面端见 {@code desktop/lib/backend.js}，Server 模式见 pom 的 spring-boot 插件 jvmArguments）：
     * 模型网关/代理对空闲连接的回收往往更早，过长保活会让池中缓存对端已静默关闭（RST/丢弃）的
     * 死连接，下次复用即触发 Connection reset。该属性由 JDK 的 HttpClient 在类初始化时读取，
     * 因此不能在此处按实例临时设置（构建完再设置对已初始化的实现无效）。
     *
     * <p><b>关于 TLS 校验</b>：默认严格校验证书链与主机名。
     * 内网自建端点常用自签证书或直接 IP + HTTPS，会报
     * {@code No subject alternative names matching IP address x.x.x.x found}。
     * 此时可通过 {@code HARNESS_LLM_INSECURE_SKIP_VERIFY=true} 关闭校验。
     * 由于该开关影响安全边界，这里在启动时打一条 WARN，避免「开了却不知道」。
     */

    /**
     * 一次模型调用使用的端点（由当前活跃模型提供商解析得到）。
     *
     * @param timeoutSeconds     「请求发出 → 收到响应头」的超时（JDK 的 HttpRequest.timeout 语义）
     * @param idleTimeoutSeconds 响应体读取阶段的空闲超时：超过该时长无任何数据即判定上游挂死；&lt;=0 表示不启用
     */
    public record Endpoint(
            String baseUrl,
            String apiKey,
            String model,
            boolean thinking,
            int timeoutSeconds,
            int idleTimeoutSeconds) {}

    /** 一次流式增量（正文/思考）。 */
    public record Delta(String reasoning, String content) {}

    /** 一次完整（累积完成）的工具调用。 */
    public record ToolCallRef(String id, String name, String arguments) {}

    /**
     * 一次模型流式调用的收尾结论。
     *
     * @param finishReason 末块上报的 finish_reason（stop / tool_calls / length / content_filter…）；缺失为 null
     * @param doneSeen     是否收到上游的 {@code [DONE]} 结束标记
     */
    public record StreamOutcome(String finishReason, boolean doneSeen) {

        /** 是否被截断（达到输出长度上限）：内容不完整，与「模型正常答完」必须区分。 */
        public boolean truncated() {
            return "length".equals(finishReason);
        }

        /**
         * 是否为「静默断流」：既没有 {@code [DONE]}，也没有任何 finish_reason。
         *
         * <p>正常收尾必然带其中之一；两者都缺失意味着连接被上游/网关/代理提前关闭。
         * 此前这种情况与正常完成不可区分，于是被当成「答完了」，用户看到回复莫名截断却不报错。
         */
        public boolean interrupted() {
            return !doneSeen && finishReason == null;
        }
    }

    /**
     * 取消令牌：cancel() 会关闭正在读取的模型响应流，使阻塞的读取立刻返回并抛 {@link CancelledException}，
     * 并顺带执行工具侧注册的取消任务（如终止在途的前台命令进程树）。
     * 用于用户点击「停止」时打断当前模型调用（同一会话的运行由 ChatStreamService 管理）。
     */
    public static class CancelToken {
        private volatile boolean cancelled;
        private volatile InputStream stream;
        private final List<Runnable> cancelTasks = new java.util.concurrent.CopyOnWriteArrayList<>();

        public boolean isCancelled() {
            return cancelled;
        }

        /** 注册取消任务（工具阻塞执行期间挂接；任务须幂等，可重复执行）。 */
        public void addCancelTask(Runnable task) {
            if (task != null) {
                cancelTasks.add(task);
            }
        }

        /** 移除已注册的取消任务（工具结束后清理，避免下次误触发）。 */
        public void removeCancelTask(Runnable task) {
            if (task != null) {
                cancelTasks.remove(task);
            }
        }

        public void cancel() {
            cancelled = true;
            for (Runnable task : cancelTasks) {
                try {
                    task.run();
                } catch (Throwable ignored) {
                    // 单个取消任务失败不影响整体中断
                }
            }
            InputStream s = stream;
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // 关闭失败不影响中断状态
                }
            }
        }
    }

    /** 生成被用户主动中断（区别于 API/网络错误）。 */
    public static class CancelledException extends RuntimeException {
        public CancelledException() {
            super("生成已中断");
        }
    }

    /**
     * 非流式的一次性补全：发了什么就等一个完整回答。
     *
     * <h2>为什么需要它（与 streamChat 的分工）</h2>
     *
     * <p>{@link #streamChat} 服务于「用户正在等的对话」：边收边显示、可中断、带工具调用。
     * 而有些场景只是「让模型写一段文本」——例如把一个会话转成 Agent 时自动生成 README。
     * 那种场景不需要流式（用户看不到也等得起几秒），用流式反而要额外接一堆回调、
     * 还要自己拼装 delta，代码更长、失败路径更多。
     *
     * <h2>为什么用 stream=true 但在这里聚合</h2>
     *
     * <p>项目里所有厂商配置都按流式验证过（{@code stream_options.include_usage} 等），
     * 另开一条非流式请求路径会引入第二种协议形态，配置与超时行为都要重新验证一遍。
     * 因此这里复用同一条流式通道，只是把增量拼成一个字符串返回。
     *
     * @param endpoint 目标端点
     * @param messages 完整的消息列表
     * @param timeoutSeconds 整体超时（这类调用宜短，比如 60 秒；等太久会卡住用户的操作）
     * @return 模型输出的完整正文（可能为空串）
     * @throws BizException 未配置 Key、网络失败或上游报错
     */
    public String completeOnce(Endpoint endpoint, List<Map<String, Object>> messages, int timeoutSeconds) {
        StringBuilder out = new StringBuilder();
        // 用一个足够短的超时：这类调用是「顺手补全」，不该让用户等太久
        Endpoint shortTimeout = new Endpoint(
                endpoint.baseUrl(),
                endpoint.apiKey(),
                endpoint.model(),
                endpoint.thinking(),
                timeoutSeconds,
                endpoint.idleTimeoutSeconds());
        streamChat(
                shortTimeout,
                messages,
                null,
                delta -> {
                    if (delta.content() != null) {
                        out.append(delta.content());
                    }
                },
                null,
                null,
                null,
                new CancelToken());
        return out.toString();
    }

    /**
     * 调用 OpenAI 兼容对话接口（流式）。
     *
     * @param endpoint 模型端点（baseUrl / apiKey / model / thinking / 超时）
     * @param messages 消息列表（含 system 提示，OpenAI 格式；可为 null）
     * @param tools OpenAI tools 定义列表（可为 null / 空表示不提供工具）
     * @param onDelta 每个增量回调（思考 / 正文）
     * @param onToolCall 流结束后每个工具调用回调（参数已累积完整）
     * @param onUsage 最终 usage 回调（可能为 null）
     * @param onNotice 面向用户的非致命提示回调（如「正在重试」）；可为 null
     * @param token 取消令牌；为 null 表示不可取消。用户中断时调用 {@link CancelToken#cancel()}，
     *     阻塞读取会抛 {@link CancelledException}
     * @return 本次流式调用的收尾结论（finish_reason / 是否收到 [DONE]），供调用方区分
     *     「正常答完」「被截断」「静默断流」；断流时不会回调 onToolCall
     */
    public StreamOutcome streamChat(
            Endpoint endpoint,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> tools,
            Consumer<Delta> onDelta,
            Consumer<ToolCallRef> onToolCall,
            Consumer<Map<String, Object>> onUsage,
            Consumer<String> onNotice,
            CancelToken token) {
        if (endpoint.apiKey() == null || endpoint.apiKey().isBlank()) {
            throw new BizException(500, "未配置 API Key：请在右上角「设置-模型」中配置，或设置环境变量 DEEPSEEK_API_KEY");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", endpoint.model());
        body.put("messages", messages);
        body.put("stream", true);
        // 流式下显式要求末块携带 usage：DeepSeek 默认会给，OpenAI 兼容厂商普遍不给，
        // 缺失会导致「缓存命中 / tokens」等统计无数据
        body.put("stream_options", Map.of("include_usage", true));
        if (endpoint.thinking()) {
            body.put("thinking", Map.of("type", "enabled"));
        }
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            // 不主动选择工具，由模型自行判断
            body.put("tool_choice", "auto");
        }

        HttpRequest request;
        try {
            String json = objectMapper.writeValueAsString(body);
            request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint.baseUrl() + "/chat/completions"))
                    .timeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("Authorization", "Bearer " + endpoint.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            throw new BizException(500, "构建模型请求失败: " + e.getMessage());
        }

        // 失败重试：send 阶段的 IOException（连接被网关静默关闭/RST）与可恢复的上游状态码
        // （429 限流、5xx 服务端错误）都做有限次退避重试。
        // 安全性：重试只发生在「尚未开始消费响应流」时（连接未建立，或状态码非 200），
        // 此时模型不可能已产出增量、更不会执行工具，重放不会重复计费或造成重复副作用。
        //
        // 「等待响应头超时」同样重试：OpenAI 兼容接口一旦受理请求就会立刻回 200 响应头，
        // 正文再逐片流出；响应头在超时时间内都没到，说明请求根本没被正常受理（连接池里的
        // 死连接被网关半关闭、或中间层挂住），而不是模型在慢慢算。这类超时几乎必然
        // 「零产出」，换一条连接重连通常立刻成功——此前直接判失败，用户看到的就是莫名中断。
        HttpResponse<InputStream> response = null;
        IOException lastIo = null;
        String lastErrorBody = null;
        int ioAttempts = 0; // 连接类失败已重试次数（与原 MAX_ATTEMPTS 语义一致）
        int headerTimeouts = 0; // 等待响应头超时已重试次数
        long headerPhaseStart = System.currentTimeMillis();
        while (response == null) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            try {
                HttpResponse<InputStream> attemptResponse =
                        httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
                int status = attemptResponse.statusCode();
                if (status == 200) {
                    response = attemptResponse;
                    break;
                }
                lastErrorBody = readErrorBody(attemptResponse.body());
                if (!isRetryableStatus(status) || ioAttempts >= MAX_ATTEMPTS - 1) {
                    log.error("模型 API 调用失败: url={}, status={}, body={}", endpoint.baseUrl(), status, lastErrorBody);
                    throw new BizException(502, upstreamErrorMessage(status, lastErrorBody));
                }
                ioAttempts++;
                long waitMs = retryDelayMs(
                        ioAttempts,
                        attemptResponse.headers().firstValue("Retry-After").orElse(null));
                log.warn(
                        "模型 API 返回可重试状态 {}（第 {} 次尝试），{}ms 后重试: url={}, body={}",
                        status,
                        ioAttempts,
                        waitMs,
                        endpoint.baseUrl(),
                        abbreviate(lastErrorBody));
                sleepBeforeRetry(waitMs, token);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BizException(502, "请求被中断");
            } catch (java.net.http.HttpTimeoutException e) {
                // 等待响应头超时：按「请求未被受理」处理并有限重试（见上文的判据说明）
                lastIo = e;
                headerTimeouts++;
                long elapsed = System.currentTimeMillis() - headerPhaseStart;
                boolean budgetLeft = elapsed + endpoint.timeoutSeconds() * 1000L <= HEADER_WAIT_BUDGET_MS;
                if (headerTimeouts > HEADER_TIMEOUT_MAX_RETRIES || !budgetLeft) {
                    log.error(
                            "等待模型响应头超时（单次 {}s，已重试 {} 次，累计 {}ms）: url={}",
                            endpoint.timeoutSeconds(),
                            headerTimeouts - 1,
                            elapsed,
                            endpoint.baseUrl());
                    throw new BizException(
                            502,
                            "等待模型响应超时（" + endpoint.timeoutSeconds() + "s，已重试 " + (headerTimeouts - 1)
                                    + " 次）：上游始终未开始响应，请稍后重试或检查网络/模型配置");
                }
                long waitMs = retryDelayMs(headerTimeouts, null);
                log.warn(
                        "等待模型响应头超时（{}s，第 {} 次），{}ms 后重连重试: url={}",
                        endpoint.timeoutSeconds(),
                        headerTimeouts,
                        waitMs,
                        endpoint.baseUrl());
                notifyRetry(onNotice, "等待模型响应超时，正在重试（第 " + headerTimeouts + " 次）…");
                sleepBeforeRetry(waitMs, token);
            } catch (IOException e) {
                lastIo = e;
                if (ioAttempts >= MAX_ATTEMPTS - 1) {
                    break;
                }
                ioAttempts++;
                long waitMs = retryDelayMs(ioAttempts, null);
                log.warn(
                        "连接模型 API 失败（{}，第 {} 次尝试），{}ms 后重试: {}",
                        endpoint.baseUrl(),
                        ioAttempts,
                        waitMs,
                        e.getMessage());
                sleepBeforeRetry(waitMs, token);
            }
        }
        if (response == null) {
            // 连接类失败重试耗尽：用最后一次的真实原因收尾，避免带着 null 继续往下走
            log.error(
                    "连接模型 API 失败且重试耗尽: url={}, 原因={}", endpoint.baseUrl(), lastIo == null ? "未知" : lastIo.getMessage());
            throw new BizException(
                    502, "连接模型 API 失败（" + endpoint.baseUrl() + "）: " + (lastIo == null ? "未知错误" : lastIo.getMessage()));
        }

        // 记录响应流，便于取消令牌从其他线程关闭以打断阻塞读取
        // 读取阶段空闲看门狗：HttpRequest.timeout 只管到「响应头到达」，响应体读取阶段没有任何超时，
        // 上游只挂不断时本轮会永久卡住（前端一直「生成中」且无从察觉）。这里按「两片数据之间的间隔」
        // 判定，超时即关闭底层流，使阻塞中的 readLine 立刻返回。
        IdleWatchdogInputStream watchdog = null;
        InputStream in = response.body();
        if (endpoint.idleTimeoutSeconds() > 0) {
            watchdog = new IdleWatchdogInputStream(in, endpoint.idleTimeoutSeconds() * 1000L);
            watchdog.start();
            in = watchdog;
        }
        if (token != null) {
            token.stream = in;
        }

        StreamOutcome outcome = consumeStream(in, onDelta, onToolCall, onUsage, token, watchdog, endpoint);
        if (outcome.interrupted()) {
            // 关键可观测性：这种「没有任何结束信号」的断流此前是完全静默的，
            // 现在既打日志，也把结论回传给调用方（据此向用户给出明确提示，而不是当成答完）
            log.warn("模型流未收到任何结束信号即被关闭（[DONE] 与 finish_reason 均缺失），判定为断流: url={}", endpoint.baseUrl());
        }
        return outcome;
    }

    /**
     * 兼容旧调用方的重载：不接收面向用户的提示回调（无「正在重试」提示）。
     *
     * <p>保留它是为了让「解释命令 / 上下文压缩」这类轻量内部调用不必关心提示通道。
     */
    public StreamOutcome streamChat(
            Endpoint endpoint,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> tools,
            Consumer<Delta> onDelta,
            Consumer<ToolCallRef> onToolCall,
            Consumer<Map<String, Object>> onUsage,
            CancelToken token) {
        return streamChat(endpoint, messages, tools, onDelta, onToolCall, onUsage, null, token);
    }

    /** 安全地发出一条提示：回调自身异常不得影响重试主流程。 */
    private void notifyRetry(Consumer<String> onNotice, String message) {
        if (onNotice == null) {
            return;
        }
        try {
            onNotice.accept(message);
        } catch (RuntimeException e) {
            log.debug("下发重试提示失败: {}", e.getMessage());
        }
    }

    /**
     * 消费上游 SSE 字节流：解析增量、累积工具调用、判定收尾结论。
     *
     * <p>包内可见以便单测直接喂入构造好的 SSE 文本（不必真实联网），
     * 覆盖「正常结束 / 长度截断 / 静默断流」三类收尾路径。
     *
     * @param in         SSE 字节流（可能已被空闲看门狗包装）
     * @param watchdog   空闲看门狗，可为 null；用于把「读失败」区分为「上游挂死」
     * @return 收尾结论；断流时 {@code interrupted()} 为 true，且不会回调 onToolCall
     */
    StreamOutcome consumeStream(
            InputStream in,
            Consumer<Delta> onDelta,
            Consumer<ToolCallRef> onToolCall,
            Consumer<Map<String, Object>> onUsage,
            CancelToken token,
            IdleWatchdogInputStream watchdog,
            Endpoint endpoint) {
        // tool_calls 流式累积：index -> id/name/arguments 片段
        Map<Integer, String> callIds = new HashMap<>();
        Map<Integer, String> callNames = new HashMap<>();
        Map<Integer, StringBuilder> callArgs = new HashMap<>();
        // 结束判定：正常收尾必有一个结束信号 —— 上游的 "[DONE]" 标记，或末块的 finish_reason。
        // 两者都缺失说明连接是被上游/网关/代理提前掐断的（静默断流），而不是模型答完了：
        // 此前这两种情况走的是同一个出口，于是「被掐断」被当成正常完成，回复突然没了却不报错。
        boolean doneSeen = false;
        String finishReason = null;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (token != null && token.isCancelled()) {
                    throw new CancelledException();
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if (data.equals("[DONE]")) {
                    doneSeen = true;
                    break;
                }
                JsonNode node = objectMapper.readTree(data);
                if (node.has("error") && !node.get("error").isNull()) {
                    throw new BizException(502, "模型返回错误: " + node.get("error").asText());
                }
                JsonNode choices = node.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode choice = choices.get(0);
                    JsonNode delta = choice.path("delta");
                    String reasoning = textOrNull(delta, "reasoning_content");
                    String content = textOrNull(delta, "content");
                    if (reasoning != null || content != null) {
                        onDelta.accept(new Delta(reasoning, content));
                    }
                    JsonNode toolCalls = delta.path("tool_calls");
                    if (toolCalls.isArray()) {
                        for (JsonNode tc : toolCalls) {
                            int index = tc.path("index").asInt(0);
                            String id = textOrNull(tc, "id");
                            JsonNode fn = tc.path("function");
                            String name = textOrNull(fn, "name");
                            String args = textOrNull(fn, "arguments");
                            if (id != null) callIds.put(index, id);
                            if (name != null) callNames.put(index, name);
                            if (args != null) {
                                callArgs.computeIfAbsent(index, k -> new StringBuilder())
                                        .append(args);
                            }
                        }
                    }
                    String reason = textOrNull(choice, "finish_reason");
                    if (reason != null) {
                        finishReason = reason;
                    }
                }
                JsonNode usage = node.path("usage");
                if (onUsage != null && usage.isObject() && usage.size() > 0) {
                    Map<String, Object> usageMap =
                            objectMapper.convertValue(usage, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    onUsage.accept(usageMap);
                }
            }
        } catch (IOException e) {
            // 用户中断导致流被关闭属正常路径
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            // 空闲看门狗触发的关闭：给出可读结论（而不是笼统的「读取模型流失败」）
            if (watchdog != null && watchdog.timedOut()) {
                int idleSeconds = endpoint == null ? 0 : endpoint.idleTimeoutSeconds();
                log.error("模型流读取空闲超时（{}s 内无任何数据），已中断本轮", idleSeconds);
                throw new BizException(502, "模型响应中断：超过 " + idleSeconds + "s 未收到任何数据（连接可能已挂死）。已保留本次已生成的内容。");
            }
            throw new BizException(502, "读取模型流失败: " + e.getMessage());
        }

        StreamOutcome outcome = new StreamOutcome(finishReason, doneSeen);
        if (outcome.interrupted()) {
            // 断流时工具参数可能只是半个 JSON（被截断），执行它风险高于收益，故不下发
            log.warn("模型流缺少结束信号（[DONE] 与 finish_reason 均缺失），已累积工具调用 {} 个（不下发执行）", callArgs.size());
            return outcome;
        }

        // 流结束后按 index 顺序回调累积完成的工具调用
        List<Integer> indexes = new ArrayList<>(callArgs.keySet());
        indexes.sort(Integer::compareTo);
        for (Integer index : indexes) {
            if (callNames.containsKey(index) && onToolCall != null) {
                onToolCall.accept(new ToolCallRef(
                        callIds.getOrDefault(index, ""),
                        callNames.get(index),
                        callArgs.get(index).toString()));
            }
        }
        return outcome;
    }

    private String readErrorBody(InputStream body) {
        try (InputStream in = body) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<unreadable>";
        }
    }

    /** 该状态码是否值得重试：限流（429）与服务端错误（5xx）通常是瞬时的，重试即可恢复。 */
    private boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    /**
     * 组装抛给上层的错误文案：保留上游错误体（截断）以便直接看出是限流、余额还是鉴权问题，
     * 而不是此前只有一句「模型调用失败（HTTP 429）」，无从判断该重试还是该改配置。
     */
    private String upstreamErrorMessage(int status, String errorBody) {
        String hint =
                switch (status) {
                    case 429 -> "（上游限流或额度用尽，已重试仍失败；请稍后再试或检查账户额度/并发设置）";
                    case 401, 403 -> "（鉴权失败，请检查「设置-模型」中的 API Key）";
                    case 402 -> "（账户余额不足，请充值后重试）";
                    default -> status >= 500 ? "（上游服务暂时不可用，已重试仍失败）" : "";
                };
        String detail = isBlankBody(errorBody) ? "" : "：" + abbreviate(errorBody);
        return "模型调用失败（HTTP " + status + "）" + hint + detail;
    }

    private boolean isBlankBody(String body) {
        return body == null || body.isBlank() || "<unreadable>".equals(body);
    }

    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= 500 ? trimmed : trimmed.substring(0, 500) + "…(已截断)";
    }

    /**
     * 计算退避等待时长：优先尊重上游的 {@code Retry-After}（秒数或 HTTP 日期），
     * 否则按指数退避（1s / 2s …）并叠加抖动，避免多个并发会话同时重试再次打满上游。
     */
    private long retryDelayMs(int attempt, String retryAfterHeader) {
        Long upstream = parseRetryAfterMs(retryAfterHeader);
        if (upstream != null) {
            return Math.min(Math.max(upstream, 0L), RETRY_MAX_DELAY_MS);
        }
        long exponential = RETRY_BASE_DELAY_MS * (1L << Math.min(attempt - 1, 5));
        long jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 500);
        return Math.min(exponential + jitter, RETRY_MAX_DELAY_MS);
    }

    /** 解析 Retry-After：支持秒数与 HTTP-date 两种形式；无法解析时返回 null（改用指数退避）。 */
    private Long parseRetryAfterMs(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.trim();
        try {
            return Long.parseLong(value) * 1000L;
        } catch (NumberFormatException ignored) {
            // 非秒数：按 HTTP-date 继续尝试
        }
        try {
            java.time.ZonedDateTime target =
                    java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
            return Math.max(
                    java.time.Duration.between(java.time.ZonedDateTime.now(target.getZone()), target)
                            .toMillis(),
                    0L);
        } catch (Exception e) {
            return null;
        }
    }

    /** 退避等待；用户在此期间点击「停止」可立即中断本次等待。 */
    private void sleepBeforeRetry(long waitMs, CancelToken token) {
        long deadline = System.currentTimeMillis() + Math.max(waitMs, 0);
        while (System.currentTimeMillis() < deadline) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            try {
                Thread.sleep(Math.min(200L, Math.max(deadline - System.currentTimeMillis(), 1L)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BizException(502, "请求被中断");
            }
        }
    }

    /**
     * 响应体读取的空闲看门狗：包装底层流，记录最近一次「成功读到数据」的时间；
     * 后台线程发现超过 {@code idleMillis} 没有新数据时关闭底层流，
     * 使阻塞在 {@code readLine()} 的读线程立刻返回（表现为 IOException）。
     *
     * <p>存在的意义：{@code HttpRequest.timeout} 只覆盖到响应头到达，响应体一旦开始传输就没有任何
     * 超时约束。上游「只挂不断」（TCP 连接不关、也不发数据）时，本轮会永久卡住，
     * 且因为没有任何事件下发，前端只看到「一直生成中」，不会有报错——正是难以排查的中断形态之一。
     */
    static final class IdleWatchdogInputStream extends java.io.FilterInputStream {

        private final long idleMillis;
        private final java.util.concurrent.atomic.AtomicLong lastReadAt = new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicBoolean timedOut =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final Thread thread;

        IdleWatchdogInputStream(InputStream in, long idleMillis) {
            super(in);
            this.idleMillis = idleMillis;
            this.lastReadAt.set(System.currentTimeMillis());
            this.thread = new Thread(this::watch, "model-stream-idle-watchdog");
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        /** 停止看门狗（读流结束后调用，避免线程空转）。 */
        void stop() {
            thread.interrupt();
        }

        /** 是否因空闲超时而关闭了流（供调用方区分「上游挂死」与普通读取失败）。 */
        boolean timedOut() {
            return timedOut.get();
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                lastReadAt.set(System.currentTimeMillis());
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                lastReadAt.set(System.currentTimeMillis());
            }
            return n;
        }

        private void watch() {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(Math.min(1_000L, Math.max(idleMillis / 4, 100L)));
                } catch (InterruptedException e) {
                    return;
                }
                if (System.currentTimeMillis() - lastReadAt.get() > idleMillis) {
                    timedOut.set(true);
                    try {
                        // 关闭底层流：阻塞中的 read 会立即返回/抛 IOException
                        in.close();
                    } catch (IOException ignored) {
                        // 关闭失败不影响超时判定
                    }
                    return;
                }
            }
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isEmpty() ? null : text;
    }
}
