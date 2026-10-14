package com.deepseek.harness.business.service;

import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    /**
     * 模型调用专用的 HttpClient。
     *
     * <p>空闲连接保活时间由 JVM 启动参数 {@code -Djdk.httpclient.keepalive.timeout=15} 配置
     * （桌面端见 {@code desktop/lib/backend.js}，Server 模式见 pom 的 spring-boot 插件 jvmArguments）：
     * 模型网关/代理对空闲连接的回收往往更早，过长保活会让池中缓存对端已静默关闭（RST/丢弃）的
     * 死连接，下次复用即触发 Connection reset。该属性由 JDK 的 HttpClient 在类初始化时读取，
     * 因此不能在此处按实例临时设置（构建完再设置对已初始化的实现无效）。
     */
    private final HttpClient httpClient =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** 一次模型调用使用的端点（由当前活跃模型提供商解析得到）。 */
    public record Endpoint(String baseUrl, String apiKey, String model, boolean thinking, int timeoutSeconds) {}

    /** 一次流式增量（正文/思考）。 */
    public record Delta(String reasoning, String content) {}

    /** 一次完整（累积完成）的工具调用。 */
    public record ToolCallRef(String id, String name, String arguments) {}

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
     * 调用 OpenAI 兼容对话接口（流式）。
     *
     * @param endpoint 模型端点（baseUrl / apiKey / model / thinking / 超时）
     * @param messages 消息列表（含 system 提示，OpenAI 格式；可为 null）
     * @param tools OpenAI tools 定义列表（可为 null / 空表示不提供工具）
     * @param onDelta 每个增量回调（思考 / 正文）
     * @param onToolCall 流结束后每个工具调用回调（参数已累积完整）
     * @param onUsage 最终 usage 回调（可能为 null）
     * @param token 取消令牌；为 null 表示不可取消。用户中断时调用 {@link CancelToken#cancel()}，
     *     阻塞读取会抛 {@link CancelledException}
     */
    public void streamChat(
            Endpoint endpoint,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> tools,
            Consumer<Delta> onDelta,
            Consumer<ToolCallRef> onToolCall,
            Consumer<Map<String, Object>> onUsage,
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

        // 仅对 send（连接建立/请求写出）阶段的 IOException 做一次安全重试：此时请求尚未发出/未收到响应，
        // 模型未开始生成（不产生 token、不执行工具），重放不会重复计费或重复副作用。
        // 典型场景：连接池缓存的空闲连接被网关/代理静默关闭（RST），复用即触发 Connection reset，重试即恢复。
        HttpResponse<InputStream> response = null;
        IOException lastIo = null;
        for (int attempt = 1; attempt <= 2 && response == null; attempt++) {
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BizException(502, "请求被中断");
            } catch (IOException e) {
                lastIo = e;
                if (attempt == 1) {
                    log.warn("连接模型 API 失败（{}），将重试一次: {}", endpoint.baseUrl(), e.getMessage());
                }
            }
        }
        if (response == null) {
            throw new BizException(
                    502, "连接模型 API 失败（" + endpoint.baseUrl() + "）: " + (lastIo == null ? "未知错误" : lastIo.getMessage()));
        }

        if (response.statusCode() != 200) {
            String errBody = readErrorBody(response.body());
            log.error("模型 API 调用失败: url={}, status={}, body={}", endpoint.baseUrl(), response.statusCode(), errBody);
            throw new BizException(502, "模型调用失败（HTTP " + response.statusCode() + "）");
        }

        // 记录响应流，便于取消令牌从其他线程关闭以打断阻塞读取
        InputStream in = response.body();
        if (token != null) {
            token.stream = in;
        }

        // tool_calls 流式累积：index -> id/name/arguments 片段
        Map<Integer, String> callIds = new HashMap<>();
        Map<Integer, String> callNames = new HashMap<>();
        Map<Integer, StringBuilder> callArgs = new HashMap<>();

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
                if (data.isEmpty() || data.equals("[DONE]")) {
                    break;
                }
                JsonNode node = objectMapper.readTree(data);
                if (node.has("error") && !node.get("error").isNull()) {
                    throw new BizException(502, "模型返回错误: " + node.get("error").asText());
                }
                JsonNode choices = node.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode delta = choices.get(0).path("delta");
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
            throw new BizException(502, "读取模型流失败: " + e.getMessage());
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
    }

    private String readErrorBody(InputStream body) {
        try (InputStream in = body) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<unreadable>";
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
