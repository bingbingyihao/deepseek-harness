package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.tool.Tool;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.deepseek.harness.business.tool.ToolResult;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 对话流式服务：调用 DeepSeek 真实模型，支持内置工具调用循环。
 *
 * <p>单轮用户消息内最多执行 {@link #MAX_TOOL_ROUNDS} 次模型调用：模型请求工具 → 执行并回传结果 →
 * 再调用模型，直到模型直接给出正文。SSE 事件：reasoning_start → reasoning_step ×N →
 * tool ×N（running → done）→ message_start → message_delta ×N → stats → done。
 *
 * <p>历史落库：含工具调用的 assistant 轮次与 role=tool 的结果均独立成行，
 * 供下一轮对话重建 OpenAI 消息序列；展示用的最终 assistant 行携带聚合的工具卡片。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatStreamService {

    private static final int MAX_TOOL_ROUNDS = 6;

    private final SessionService sessionService;
    private final MessageService messageService;
    private final WorkspaceService workspaceService;
    private final ConfigService configService;
    private final ToolRegistry toolRegistry;
    private final DeepSeekClient deepSeekClient;
    private final DeepSeekProperties deepSeekProperties;
    private final ObjectMapper objectMapper;

    private final ExecutorService executor = Executors.newCachedThreadPool();

    /** 单轮工具调用的结果。 */
    private record ToolRound(
            String content,
            List<DeepSeekClient.ToolCallRef> calls,
            List<Map<String, Object>> callDefs,
            Map<String, Object> usage) {}

    public SseEmitter stream(Long sessionId, String content) {
        sessionService.require(sessionId);

        // 先落库用户消息
        messageService.save(sessionId, "user", content, null, null, null, null, null, null, null);
        // 未命名会话自动用首条消息命名，并刷新会话活跃时间
        sessionService.onMessage(sessionId, content);

        SseEmitter emitter = new SseEmitter(0L);
        executor.execute(() -> handle(emitter, sessionId));
        return emitter;
    }

    private void handle(SseEmitter emitter, Long sessionId) {
        long start = System.currentTimeMillis();
        ToolContext toolContext = buildToolContext(sessionId);
        List<Map<String, Object>> messages = messageService.buildLlmMessages(sessionId);
        List<Map<String, Object>> toolDefs = toolRegistry.definitions(capabilitiesFor(permission()));

        // 跨轮次的展示状态
        StringBuilder reasoningBuf = new StringBuilder();
        List<Map<String, Object>> steps = new ArrayList<>();
        AtomicBoolean reasoningStarted = new AtomicBoolean(false);
        AtomicBoolean reasoningEnded = new AtomicBoolean(false);
        AtomicBoolean messageStarted = new AtomicBoolean(false);
        AtomicLong firstTokenAt = new AtomicLong(-1);
        List<Map<String, Object>> displayTools = new ArrayList<>();
        long toolTotalMs = 0;
        long aggPrompt = 0;
        long aggCompletion = 0;
        long aggCacheHit = 0;
        long aggCacheMiss = 0;
        int rounds = 0;
        String finalContent = "";

        try {
            // 工具调用循环：模型要求工具时执行并回传，最多 MAX_TOOL_ROUNDS 轮
            while (rounds < MAX_TOOL_ROUNDS) {
                rounds++;
                ToolRound round = callModel(
                        emitter,
                        messages,
                        toolDefs,
                        reasoningBuf,
                        steps,
                        reasoningStarted,
                        reasoningEnded,
                        messageStarted,
                        firstTokenAt);
                aggPrompt += longOf(round.usage(), "prompt_tokens");
                aggCompletion += longOf(round.usage(), "completion_tokens");
                aggCacheHit += longOf(round.usage(), "prompt_cache_hit_tokens");
                aggCacheMiss += longOf(round.usage(), "prompt_cache_miss_tokens");

                if (round.calls().isEmpty()) {
                    // 模型直接给出正文：最终轮
                    finalContent = round.content();
                    break;
                }

                // 记录含工具调用的 assistant 轮次（供历史重建）
                String callJson = objectMapper.writeValueAsString(round.callDefs());
                messageService.save(
                        sessionId,
                        "assistant",
                        round.content() == null ? "" : round.content(),
                        deepSeekProperties.getModel(),
                        null,
                        null,
                        null,
                        null,
                        callJson,
                        null);
                // assistant 轮次加入本轮消息
                messages.add(Map.of(
                        "role",
                        "assistant",
                        "content",
                        round.content() == null ? "" : round.content(),
                        "tool_calls",
                        round.callDefs()));

                // 逐个执行工具并回传结果
                for (int i = 0; i < round.calls().size(); i++) {
                    DeepSeekClient.ToolCallRef call = round.calls().get(i);
                    long toolStart = System.currentTimeMillis();
                    String title = toolTitle(call.name(), call.arguments());

                    sendTool(emitter, call.id(), call.name(), title, "running", 0, null);

                    ToolResult result = executeTool(call, toolContext);
                    long toolMs = System.currentTimeMillis() - toolStart;
                    toolTotalMs += toolMs;

                    String detail = result.content() == null ? "" : result.content();
                    String duration = String.format("%.1fs", toolMs / 1000.0);
                    sendTool(emitter, call.id(), call.name(), title, "done", toolMs, detail);

                    Map<String, Object> card = new LinkedHashMap<>();
                    card.put("id", call.id());
                    card.put("name", call.name());
                    card.put("title", title);
                    card.put("status", "done");
                    card.put("duration", duration);
                    card.put("detail", detail);
                    displayTools.add(card);

                    // 落库 tool 结果消息
                    messageService.save(
                            sessionId,
                            "tool",
                            result.content() == null ? "" : result.content(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            call.id());
                    // 回传模型
                    messages.add(Map.of(
                            "role",
                            "tool",
                            "tool_call_id",
                            call.id(),
                            "content",
                            result.content() == null ? "" : result.content()));
                }
            }

            if (rounds >= MAX_TOOL_ROUNDS && displayTools.isEmpty()) {
                // 极端情况：多轮全是工具调用仍未收敛
                finalContent = "";
            }

            // 收尾思考（若有未结束的思考流）
            reasoningEnd(emitter, reasoningStarted, reasoningEnded, reasoningBuf, steps);

            long totalMs = System.currentTimeMillis() - start;
            String content = finalContent.isBlank() && !displayTools.isEmpty()
                    ? "（本轮通过工具完成操作）"
                    : finalContent.isBlank() ? "（模型未返回内容）" : finalContent;
            Map<String, Object> statsMap = buildStats(
                    aggPrompt,
                    aggCompletion,
                    aggCacheHit,
                    aggCacheMiss,
                    start,
                    firstTokenAt.get(),
                    steps.size(),
                    rounds,
                    toolTotalMs,
                    totalMs);
            String reasoningJson = steps.isEmpty()
                    ? null
                    : objectMapper.writeValueAsString(
                            Map.of("summary", "思考 " + steps.size() + " 步 · " + formatSec(totalMs), "steps", steps));

            ChatMessage assistantMsg = messageService.save(
                    sessionId,
                    "assistant",
                    content,
                    deepSeekProperties.getModel(),
                    reasoningJson,
                    displayTools.isEmpty() ? null : objectMapper.writeValueAsString(displayTools),
                    objectMapper.writeValueAsString(statsMap),
                    null,
                    null,
                    null);

            // 收尾：若无正文消息事件（纯思考无正文），补发空正文
            if (reasoningStarted.get() && !messageStarted.get()) {
                messageStarted.set(true);
                send(emitter, "message_start", Map.of());
            }
            send(emitter, "stats", statsMap);
            send(emitter, "done", Map.of("messageId", assistantMsg.getId()));
            emitter.complete();
        } catch (Exception e) {
            log.error("对话流式处理失败: {}", e.getMessage());
            try {
                String msg = e instanceof BizException biz
                        ? biz.getMessage()
                        : (e.getMessage() != null ? e.getMessage() : "模型调用失败");
                send(emitter, "error", Map.of("message", msg));
                emitter.complete();
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
        }
    }

    /** 一次模型调用：返回该轮正文、工具调用列表与 usage。 */
    private ToolRound callModel(
            SseEmitter emitter,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> toolDefs,
            StringBuilder reasoningBuf,
            List<Map<String, Object>> steps,
            AtomicBoolean reasoningStarted,
            AtomicBoolean reasoningEnded,
            AtomicBoolean messageStarted,
            AtomicLong firstTokenAt)
            throws IOException {
        StringBuilder contentBuf = new StringBuilder();
        AtomicReference<Map<String, Object>> usage = new AtomicReference<>();
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();

        deepSeekClient.streamChat(
                messages,
                toolDefs,
                delta -> {
                    try {
                        if (delta.reasoning() != null) {
                            if (!reasoningStarted.get()) {
                                reasoningStarted.set(true);
                                send(emitter, "reasoning_start", Map.of("summary", "深度思考中…"));
                            }
                            appendReasoning(emitter, steps, reasoningBuf, delta.reasoning());
                        }
                        if (delta.content() != null) {
                            if (reasoningStarted.get() && !reasoningEnded.get()) {
                                reasoningEnded.set(true);
                                send(emitter, "reasoning_end", Map.of());
                            }
                            if (!messageStarted.get()) {
                                messageStarted.set(true);
                                send(emitter, "message_start", Map.of());
                            }
                            if (firstTokenAt.get() < 0) {
                                firstTokenAt.set(System.currentTimeMillis());
                            }
                            contentBuf.append(delta.content());
                            send(emitter, "message_delta", Map.of("text", delta.content()));
                        }
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                },
                calls::add,
                usage::set);

        return new ToolRound(contentBuf.toString(), calls, buildCallDefs(calls), usage.get());
    }

    private void reasoningEnd(
            SseEmitter emitter,
            AtomicBoolean reasoningStarted,
            AtomicBoolean reasoningEnded,
            StringBuilder reasoningBuf,
            List<Map<String, Object>> steps)
            throws IOException {
        if (reasoningStarted.get() && !reasoningEnded.get()) {
            flushReasoning(emitter, steps, reasoningBuf);
            reasoningEnded.set(true);
            send(emitter, "reasoning_end", Map.of());
        }
    }

    private ToolResult executeTool(DeepSeekClient.ToolCallRef call, ToolContext ctx) {
        Tool tool = toolRegistry.get(call.name());
        if (tool == null) {
            return ToolResult.error("未知工具: " + call.name());
        }
        JsonNode args;
        try {
            args = objectMapper.readTree(
                    call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments());
            if (!args.isObject()) args = objectMapper.createObjectNode();
        } catch (Exception e) {
            args = objectMapper.createObjectNode();
        }
        try {
            return tool.execute(ctx, args);
        } catch (RuntimeException e) {
            log.warn("工具 {} 执行失败: {}", call.name(), e.getMessage());
            return ToolResult.error("工具执行失败: " + e.getMessage());
        }
    }

    /** 生成工具卡标题（含关键参数）。 */
    private String toolTitle(String name, String arguments) {
        String shortArgs = "";
        if (arguments != null) {
            try {
                JsonNode node = objectMapper.readTree(arguments);
                if (node.has("path")) {
                    shortArgs = node.get("path").asText();
                } else if (node.has("command")) {
                    String cmd = node.get("command").asText();
                    shortArgs = cmd.length() > 40 ? cmd.substring(0, 40) + "…" : cmd;
                } else if (node.has("pid")) {
                    shortArgs = "pid " + node.get("pid").asText();
                } else if (node.has("keyword")) {
                    shortArgs = "「" + node.get("keyword").asText() + "」";
                }
            } catch (Exception ignored) {
                // 忽略解析失败
            }
        }
        return switch (name) {
            case "read_file" -> "读取 " + shortArgs;
            case "list_files" -> "列出目录 " + shortArgs;
            case "search_files" -> "搜索 " + shortArgs;
            case "edit_file" -> "修改 " + shortArgs;
            case "run_command" -> "执行 " + shortArgs;
            case "process_status" -> shortArgs.isEmpty() ? "查询后台进程列表" : "查询后台进程 " + shortArgs;
            case "process_stop" -> "停止后台进程 " + shortArgs;
            case "session_info" -> "查询会话信息";
            default -> name;
        };
    }

    private void sendTool(
            SseEmitter emitter, String id, String name, String title, String status, long ms, String detail)
            throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id == null || id.isBlank() ? UUID.randomUUID().toString() : id);
        data.put("name", name);
        data.put("title", title);
        data.put("status", status);
        if ("done".equals(status)) {
            data.put("duration", String.format("%.1fs", ms / 1000.0));
            data.put("detail", detail == null ? "" : detail);
        }
        send(emitter, "tool", data);
    }

    /** 把 ToolCallRef 转成 OpenAI assistant 消息中的 tool_calls 结构。 */
    private List<Map<String, Object>> buildCallDefs(List<DeepSeekClient.ToolCallRef> calls) {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (DeepSeekClient.ToolCallRef c : calls) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", c.name());
            fn.put("arguments", c.arguments() == null ? "{}" : c.arguments());
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("id", c.id());
            call.put("type", "function");
            call.put("function", fn);
            defs.add(call);
        }
        return defs;
    }

    private ToolContext buildToolContext(Long sessionId) {
        var session = sessionService.require(sessionId);
        Path root = null;
        if (session.getWorkspaceId() != null) {
            try {
                Workspace ws = workspaceService.require(session.getWorkspaceId());
                if (ws.getPath() != null && !ws.getPath().isBlank()) {
                    Path p = Path.of(ws.getPath().trim());
                    if (Files.isDirectory(p)) {
                        root = p.toAbsolutePath().normalize();
                    } else {
                        log.warn("工作区路径不存在: {}", ws.getPath());
                    }
                }
            } catch (Exception e) {
                log.warn("解析工作区目录失败: {}", e.getMessage());
            }
        }
        return new ToolContext(root, sessionId);
    }

    private String permission() {
        try {
            return configService.get().getPermission();
        } catch (Exception e) {
            return "";
        }
    }

    /** 权限 → 允许的工具类别：禁止=无 / 只读=info+read / 其余=全部。 */
    private Set<String> capabilitiesFor(String permission) {
        if (permission == null) return Set.of();
        return switch (permission) {
            case "禁止" -> Set.of();
            case "只读" -> Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ);
                // 自动（Ask）当前自动放行写操作工具；逐次人工审批留待下一步实现
            default -> Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ, ToolRegistry.CAP_WRITE);
        };
    }

    /** 累积思考内容，按行切分为 reasoning_step 逐个下发。 */
    private void appendReasoning(
            SseEmitter emitter, List<Map<String, Object>> steps, StringBuilder reasoningBuf, String text)
            throws IOException {
        reasoningBuf.append(text);
        int idx;
        while ((idx = reasoningBuf.indexOf("\n")) >= 0) {
            String line = reasoningBuf.substring(0, idx).trim();
            reasoningBuf.delete(0, idx + 1);
            if (!line.isEmpty()) {
                emitStep(emitter, steps, line);
            }
        }
    }

    /** 思考结束时把缓冲区内未成行的剩余内容作为最后一步补发。 */
    private void flushReasoning(SseEmitter emitter, List<Map<String, Object>> steps, StringBuilder reasoningBuf)
            throws IOException {
        String line = reasoningBuf.toString().trim();
        reasoningBuf.setLength(0);
        if (!line.isEmpty()) {
            emitStep(emitter, steps, line);
        }
    }

    private void emitStep(SseEmitter emitter, List<Map<String, Object>> steps, String line) throws IOException {
        String title = line.length() > 24 ? line.substring(0, 24) + "…" : line;
        int index = steps.size();
        steps.add(Map.of("title", title, "detail", line));
        send(emitter, "reasoning_step", Map.of("index", index, "title", title, "detail", line));
    }

    /** 依据累积 usage 与耗时生成会话统计。 */
    private Map<String, Object> buildStats(
            long inputTokens,
            long outputTokens,
            long cacheHit,
            long cacheMiss,
            long start,
            long firstTokenAt,
            int steps,
            int rounds,
            long toolMs,
            long totalMs) {
        double totalSec = Math.max(totalMs, 1) / 1000.0;
        long firstTokenMs = firstTokenAt > 0 ? firstTokenAt - start : totalMs;
        String cacheHitPct =
                cacheHit + cacheMiss > 0 ? Math.round(cacheHit * 100.0 / (cacheHit + cacheMiss)) + "%" : "0%";

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("turns", rounds);
        stats.put("steps", steps);
        stats.put("llmTime", formatSec(totalMs));
        stats.put("toolTime", String.format("%.1fs", toolMs / 1000.0));
        stats.put("firstToken", formatSec(firstTokenMs));
        stats.put("tokPerSec", String.format("%.1f", outputTokens / totalSec));
        stats.put("cacheHit", cacheHitPct);
        stats.put("inputTokens", formatK(inputTokens));
        stats.put("outputTokens", formatK(outputTokens));
        return stats;
    }

    private long longOf(Map<String, Object> usage, String key) {
        if (usage == null) {
            return 0;
        }
        Object value = usage.get(key);
        return value instanceof Number num ? num.longValue() : 0;
    }

    private String formatK(long tokens) {
        return String.format("%.1fk", tokens / 1000.0);
    }

    private String formatSec(long ms) {
        return String.format("%.1fs", ms / 1000.0);
    }

    private void send(SseEmitter emitter, String name, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data));
    }
}
