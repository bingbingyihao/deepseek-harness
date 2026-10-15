package com.deepseek.harness.business.mcp;

import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.common.EnvGuard;
import com.deepseek.harness.common.PublicHostGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * 一个 MCP Server 的会话客户端（stdio / Streamable HTTP）。
 *
 * <p>支持最小协议子集：initialize 握手 → notifications/initialized →
 * tools/list / tools/call，按 MCP 规范使用新行分隔的 JSON-RPC 2.0。
 * 连接按需建立并在服务端关闭时回收；同一会话内请求串行执行。
 */
@Slf4j
public class McpSession implements AutoCloseable {

    /** MCP 工具定义（名称/描述/参数 JSON Schema）。 */
    public record ToolDef(String name, String description, Map<String, Object> parameters) {}

    /** 尝试的协议版本（服务端不兼容时降级）。 */
    private static final List<String> PROTOCOL_VERSIONS = List.of("2025-03-26", "2024-11-05");

    private static final int INIT_TIMEOUT_SECONDS = 60;
    private static final int REQUEST_TIMEOUT_SECONDS = 300;

    /** MCP 工具结果字符上限（与内置 run_command 的 20k 口径一致，见 RunCommandTool.MAX_OUTPUT_CHARS）。 */
    private static final int MAX_RESULT_CHARS = 20_000;

    private final McpServer config;
    private final ObjectMapper mapper;
    private final Set<String> allowedCommands;
    private final Set<String> allowedHosts;
    private final HttpClient httpClient =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final Object lock = new Object();
    private final AtomicLong idSeq = new AtomicLong(1);
    private volatile boolean initialized;
    private volatile boolean closed;

    // ---- stdio 状态 ----
    private Process process;
    private BufferedWriter stdin;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

    // ---- http 状态 ----
    private volatile String sessionId;

    /** initialize 协商到的协议版本，握手完成前的请求不携带该头。 */
    private volatile String protocolVersion;

    /** 当前加载的工具缓存（连接建立后按需刷新一次）。 */
    private List<ToolDef> toolCache;

    /**
     * @param allowedCommands MCP stdio 允许的启动命令
     * @param allowedHosts    MCP HTTP 允许访问的主机（不含端口）；其余主机按 SSRF 规则拦截内网地址
     */
    public McpSession(McpServer config, ObjectMapper mapper, List<String> allowedCommands, List<String> allowedHosts) {
        this.config = config;
        this.mapper = mapper;
        this.allowedCommands = allowedCommands == null
                ? Set.of()
                : allowedCommands.stream()
                        .filter(c -> c != null && !c.isBlank())
                        .map(c -> baseNameOf(c.trim()))
                        .collect(Collectors.toUnmodifiableSet());
        this.allowedHosts = allowedHosts == null
                ? Set.of()
                : allowedHosts.stream()
                        .filter(h -> h != null && !h.isBlank())
                        .map(h -> h.trim().toLowerCase(Locale.ROOT))
                        .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isStdio() {
        return "stdio".equalsIgnoreCase(config.getTransport());
    }

    /** 获取服务器工具列表（连接未建立时自动握手）。 */
    public List<ToolDef> listTools() {
        ensureReady();
        if (toolCache != null) {
            return toolCache;
        }
        synchronized (lock) {
            if (toolCache != null) {
                return toolCache;
            }
            JsonNode result = sendReceive(buildRequest("tools/list", Map.of()), INIT_TIMEOUT_SECONDS);
            JsonNode tools = result.path("tools");
            List<ToolDef> defs = new ArrayList<>();
            if (tools.isArray()) {
                for (JsonNode t : tools) {
                    if (!t.has("name")) {
                        continue;
                    }
                    String name = t.path("name").asText();
                    String description =
                            t.hasNonNull("description") ? t.path("description").asText() : "";
                    Map<String, Object> parameters;
                    if (t.hasNonNull("inputSchema")) {
                        parameters = mapper.convertValue(
                                t.path("inputSchema"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    } else {
                        parameters = defaultSchema();
                    }
                    defs.add(new ToolDef(name, description, parameters));
                }
            }
            toolCache = defs;
            return defs;
        }
    }

    /** 调用 MCP 工具并把 content 汇总为纯文本返回。 */
    public String callTool(String toolName, JsonNode arguments) {
        ensureReady();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", toolName);
        params.put("arguments", arguments == null || !arguments.isObject() ? Map.of() : arguments);
        JsonNode result = sendReceive(buildRequest("tools/call", params), REQUEST_TIMEOUT_SECONDS);
        boolean isError = result.path("isError").asBoolean(false);
        String text = clip(renderContent(result.path("content")));
        return isError ? "MCP 工具返回错误：" + text : text;
    }

    /**
     * 截断过长的工具结果：MCP 工具输出不可控（可能是整份文件、整段日志、图片 base64），
     * 不设上限会把巨大内容灌进落库与下一轮上下文 —— 既可能撑爆 DB 列导致整轮落库失败，
     * 也会让后续请求 token 超限。口径与内置 {@code run_command} 保持一致（保留末尾）。
     */
    private static String clip(String text) {
        if (text == null || text.length() <= MAX_RESULT_CHARS) {
            return text == null ? "" : text;
        }
        log.warn("MCP 工具结果过长（{} 字符），已截断为末尾 {} 字符", text.length(), MAX_RESULT_CHARS);
        return "…（MCP 工具输出过长，仅保留末尾 " + MAX_RESULT_CHARS + " 字符）\n" + text.substring(text.length() - MAX_RESULT_CHARS);
    }

    @Override
    public void close() {
        closed = true;
        if (process != null) {
            process.destroy();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            process = null;
        }
        McpException cause = new McpException("MCP 会话已关闭");
        pending.values().forEach(f -> f.completeExceptionally(cause));
        pending.clear();
    }

    public String displayName() {
        return config.getName() == null || config.getName().isBlank() ? ("mcp-" + config.getId()) : config.getName();
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private void ensureReady() {
        if (closed) {
            throw new McpException("MCP Server 会话已关闭: " + displayName());
        }
        if (initialized) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                throw new McpException("MCP Server 会话已关闭: " + displayName());
            }
            if (!initialized) {
                initialize();
            }
        }
    }

    private void initialize() {
        McpException lastError = null;
        for (String version : PROTOCOL_VERSIONS) {
            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("protocolVersion", version);
                params.put("capabilities", Map.of());
                params.put("clientInfo", Map.of("name", "deepseek-harness", "version", "0.1.0"));
                sendReceive(buildRequest("initialize", params), INIT_TIMEOUT_SECONDS);
                notifyServer(new ObjectNode(mapper.getNodeFactory())
                        .put("jsonrpc", "2.0")
                        .put("method", "notifications/initialized"));
                protocolVersion = version;
                initialized = true;
                log.info("MCP Server 连接成功: {} ({}, 协议 {})", displayName(), config.getTransport(), version);
                return;
            } catch (Exception e) {
                lastError = e instanceof McpException mcp
                        ? mcp
                        : new McpException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                log.warn("MCP Server 握手失败（协议 {}）: {}", version, lastError.getMessage());
                // 重试会重新走一遍 initialize 并拿到新的会话，须丢弃上一轮失效的 session id
                sessionId = null;
            }
        }
        throw new McpException("MCP Server 初始化失败: " + displayName() + " - " + lastError.getMessage());
    }

    private ObjectNode buildRequest(String method, Map<String, Object> params) {
        ObjectNode request = mapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", idSeq.getAndIncrement());
        request.put("method", method);
        if (params != null) {
            request.set("params", mapper.valueToTree(params));
        }
        return request;
    }

    /** 发送一条无需响应的 notification（如 notifications/initialized）。 */
    private void notifyServer(ObjectNode notification) {
        if (isStdio()) {
            writeStdio(notification);
        } else {
            httpSend(notification, INIT_TIMEOUT_SECONDS, false);
        }
    }

    /** 同步请求-响应：返回 JSON-RPC 响应的 result 节点（错误时抛异常）。 */
    private JsonNode sendReceive(ObjectNode request, int timeoutSeconds) {
        JsonNode response;
        if (isStdio()) {
            response = stdioSend(request, timeoutSeconds);
        } else {
            response = httpSend(request, timeoutSeconds, true);
            if (response == null) {
                throw new McpException("MCP Server 未返回响应体: " + displayName());
            }
        }
        JsonNode error = response.path("error");
        if (error.isObject() && !error.isEmpty()) {
            String message = error.path("message").asText("未知错误");
            int code = error.path("code").asInt(-1);
            throw new McpException("MCP 返回错误（code " + code + "）: " + message);
        }
        JsonNode result = response.path("result");
        if (!result.isObject()) {
            throw new McpException("MCP 响应缺少 result: " + response);
        }
        return result;
    }

    // ---- stdio 传输 ----

    private JsonNode stdioSend(ObjectNode request, int timeoutSeconds) {
        ensureProcess();
        long id = request.path("id").asLong(-1);
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        if (id > 0) {
            pending.put(id, future);
        }
        try {
            writeStdio(request);
        } catch (Exception e) {
            pending.remove(id);
            throw new McpException("向 MCP Server 写入失败: " + displayName() + " - " + e.getMessage());
        }
        return await(future, id, timeoutSeconds);
    }

    private void ensureProcess() {
        if (process != null && process.isAlive()) {
            return;
        }
        validateCommand(config.getCommand());
        try {
            List<String> command = buildCommand();
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);
            applyEnv(pb);
            process = pb.start();
            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            Thread stdoutReader = new Thread(this::readStdoutLoop, "mcp-stdout-" + config.getId());
            stdoutReader.setDaemon(true);
            stdoutReader.start();
            Thread stderrReader = new Thread(this::readStderrLoop, "mcp-stderr-" + config.getId());
            stderrReader.setDaemon(true);
            stderrReader.start();
        } catch (IOException e) {
            throw new McpException("启动 MCP 命令失败: " + displayName() + " - " + e.getMessage());
        }
    }

    private List<String> buildCommand() {
        List<String> command = new ArrayList<>();
        command.add(config.getCommand().trim());
        if (config.getArgs() != null && !config.getArgs().isBlank()) {
            try {
                JsonNode args = mapper.readTree(config.getArgs());
                if (args.isArray()) {
                    args.forEach(a -> command.add(a.asText()));
                }
            } catch (Exception e) {
                throw new McpException("MCP 参数不是合法的 JSON 数组: " + config.getName());
            }
        }
        return command;
    }

    /**
     * stdio 启动命令白名单校验：仅允许配置清单内的可执行文件名
     * （忽略路径前缀、大小写与 .exe/.cmd/.bat 等扩展名），防止任意本地进程被拉起。
     */
    private void validateCommand(String command) {
        if (command == null || command.isBlank()) {
            return; // 非 stdio 或缺少命令时交由后续启动逻辑报错
        }
        String base = baseNameOf(command);
        if (allowedCommands.contains(base)) {
            return;
        }
        throw new McpException("MCP stdio 启动命令不在允许列表内: "
                + command.trim() + "（允许: "
                + String.join(", ", allowedCommands)
                + "；如需扩展请在 application.yml 的 harness.mcp-allowed-commands 中配置）");
    }

    /** 取可执行文件名（去掉路径前缀、小写、去掉 .exe/.cmd 等扩展名）。 */
    private static String baseNameOf(String command) {
        String name = command.trim().replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.toLowerCase(Locale.ROOT);
    }
    /**
     * MCP Streamable HTTP 目标地址校验（SSRF 防护）。
     *
     * <p>stdio 传输有启动命令白名单，http 传输此前完全没有地址校验：用户填
     * {@code http://169.254.169.254/...} 或任意内网地址即成为服务端 SSRF 出口。
     * 此处与图片识别复用同一套内网判定（{@link PublicHostGuard}），并额外支持
     * {@code harness.mcp-allowed-hosts} 白名单——本机自建 MCP Server 是常见用法，
     * 默认放行 localhost/127.0.0.1/::1；确需访问其他内网地址时由用户显式声明。
     */
    private void validateHttpUrl(String rawUrl) {
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new McpException("MCP Server 地址格式不正确: " + rawUrl);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new McpException("MCP Server 地址仅支持 http/https: " + rawUrl);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new McpException("MCP Server 地址缺少主机名: " + rawUrl);
        }
        if (allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            return;
        }
        try {
            PublicHostGuard.assertPublicHost(uri, "MCP Server 地址");
        } catch (BizException e) {
            throw new McpException(
                    e.getMessage() + "（如确需访问内网地址，请在 application.yml 的 harness.mcp-allowed-hosts 中显式声明该主机）");
        }
    }

    private void applyEnv(ProcessBuilder pb) {
        // 不继承宿主进程的全部环境变量（其中可能含 DEEPSEEK_API_KEY、数据库口令等密钥），
        // 只保留运行常用工具（npx/node/python 等）所需的基础变量，再叠加用户在配置中显式声明的 env。
        Map<String, String> env = pb.environment();
        env.clear();
        EnvGuard.putBase(env);
        if (config.getEnv() != null && !config.getEnv().isBlank()) {
            try {
                JsonNode envNode = mapper.readTree(config.getEnv());
                if (envNode.isObject()) {
                    envNode.fields().forEachRemaining(e -> {
                        String value = e.getValue().isValueNode()
                                ? e.getValue().asText()
                                : e.getValue().toString();
                        env.put(e.getKey(), value);
                    });
                }
            } catch (Exception ex) {
                log.warn("MCP 环境变量解析失败: {}", ex.getMessage());
            }
        }
    }

    private void writeStdio(JsonNode message) {
        synchronized (lock) {
            try {
                String json = mapper.writeValueAsString(message);
                stdin.write(json);
                stdin.write("\n");
                stdin.flush();
            } catch (IOException e) {
                throw new McpException("向 MCP Server 写入失败: " + e.getMessage());
            }
        }
    }

    private void readStdoutLoop() {
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!closed && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
                    continue;
                }
                try {
                    JsonNode node = mapper.readTree(trimmed);
                    JsonNode id = node.path("id");
                    if (id.isNumber() || id.isTextual()) {
                        long key = id.asLong(-1);
                        CompletableFuture<JsonNode> future = pending.remove(key);
                        if (future != null) {
                            future.complete(node);
                        }
                    }
                } catch (Exception e) {
                    log.warn("解析 MCP 响应失败: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            if (!closed) {
                log.warn("MCP Server 输出流读取中断: {}", e.getMessage());
            }
        }
    }

    private void readStderrLoop() {
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.debug("MCP {} stderr: {}", displayName(), line);
            }
        } catch (IOException ignored) {
            // 进程退出导致的读取中断属正常
        }
    }

    // ---- http 传输 ----

    /**
     * 通过 Streamable HTTP 发送一条 JSON-RPC 消息。
     *
     * @param expectResponse {@code false} 表示该消息是 notification，服务端按规范只回 202 且无响应体，
     *                       此时返回 {@code null}
     */
    private JsonNode httpSend(ObjectNode message, int timeoutSeconds, boolean expectResponse) {
        try {
            // SSRF 防护：目标地址每次发送前校验（配置可能在运行期被改，不能只在构造时查一次）
            validateHttpUrl(config.getUrl());
            Map<String, String> headers = extraHeaders();
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(config.getUrl().trim()))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("User-Agent", "deepseek-harness/0.1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(message), StandardCharsets.UTF_8));
            if (protocolVersion != null) {
                builder.header("MCP-Protocol-Version", protocolVersion);
            }
            headers.forEach(builder::header);
            if (sessionId != null) {
                builder.header("Mcp-Session-Id", sessionId);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Mcp-Session-Id").ifPresent(value -> sessionId = value);
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new McpException("MCP HTTP 状态码 " + status + ": " + abbreviate(response.body()));
            }
            String body = response.body();
            if (!expectResponse || body == null || body.isBlank()) {
                return null;
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            JsonNode parsed =
                    contentType.contains("text/event-stream") ? parseSseResponse(body, message) : mapper.readTree(body);
            return parsed;
        } catch (IOException e) {
            throw new McpException("MCP HTTP 请求失败: " + displayName() + " - " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("MCP HTTP 请求被中断");
        } catch (McpException e) {
            throw e;
        } catch (Exception e) {
            throw new McpException("MCP HTTP 响应解析失败: " + displayName() + " - " + e.getMessage());
        }
    }

    /** 解析 Streamable HTTP 的 SSE 响应：取与请求 id 匹配的 JSON-RPC 消息。 */
    private JsonNode parseSseResponse(String body, ObjectNode request) {
        JsonNode lastResponse = null;
        for (String line : body.split("\\r?\\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            String data = line.substring(5).trim();
            if (data.isEmpty()) {
                continue;
            }
            try {
                JsonNode node = mapper.readTree(data);
                JsonNode id = node.path("id");
                if (request.path("id").asLong(-1) > 0
                        && id.isNumber()
                        && id.asLong() == request.path("id").asLong()) {
                    return node;
                }
                if (node.has("result") || node.has("error")) {
                    lastResponse = node;
                }
            } catch (Exception ignored) {
                // 忽略非 JSON 心跳行
            }
        }
        if (lastResponse != null) {
            return lastResponse;
        }
        throw new McpException("MCP HTTP 未返回 JSON-RPC 响应（body 已记录日志）");
    }

    private Map<String, String> extraHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        if (config.getHeaders() != null && !config.getHeaders().isBlank()) {
            try {
                JsonNode node = mapper.readTree(config.getHeaders());
                if (node.isObject()) {
                    node.fields()
                            .forEachRemaining(
                                    e -> headers.put(e.getKey(), e.getValue().asText()));
                }
            } catch (Exception ex) {
                log.warn("MCP 请求头解析失败: {}", ex.getMessage());
            }
        }
        return headers;
    }

    // ---- 公共辅助 ----

    private JsonNode await(CompletableFuture<JsonNode> future, long id, int timeoutSeconds) {
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            pending.remove(id);
            throw new McpException("MCP 请求超时（" + timeoutSeconds + "s）: " + displayName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.remove(id);
            throw new McpException("MCP 请求被中断");
        } catch (ExecutionException e) {
            pending.remove(id);
            Throwable cause = e.getCause();
            if (cause instanceof McpException mcp) {
                throw mcp;
            }
            throw new McpException("MCP 请求失败: " + cause.getMessage());
        }
    }

    /** 把 MCP content 数组渲染为纯文本（text / resource / image 提示）。 */
    private String renderContent(JsonNode content) {
        if (content == null || !content.isArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : content) {
            String type = item.path("type").asText("text");
            switch (type) {
                case "text" -> {
                    String text = item.path("text").asText("");
                    if (!text.isEmpty()) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(text);
                    }
                }
                case "resource" -> {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append("[资源] ").append(item.path("resource").path("uri").asText(""));
                    if (item.path("resource").hasNonNull("text")) {
                        sb.append("\n")
                                .append(item.path("resource").path("text").asText(""));
                    }
                }
                case "image" -> {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append("[图片内容] data:")
                            .append(item.path("mimeType").asText("image/png"))
                            .append(",base64,")
                            .append(abbreviate(item.path("data").asText("")));
                }
                default -> {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append("[").append(type).append("] ").append(item.toString());
                }
            }
        }
        return sb.toString().trim();
    }

    private Map<String, Object> defaultSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        return schema;
    }

    private String abbreviate(String value) {
        if (value == null || value.length() <= 200) {
            return value == null ? "" : value;
        }
        return value.substring(0, 200) + "…(已截断)";
    }
}
