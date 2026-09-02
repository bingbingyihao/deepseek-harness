package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 对话流式服务：调用 DeepSeek 真实模型（deepseek-v4-flash），按 SSE 事件序列推送：
 * reasoning_start → reasoning_step ×N → reasoning_end → message_start
 * → message_delta ×N → stats → done。
 *
 * <p>事件格式与 docs/api.md 及前端 api 层保持一致。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatStreamService {

    private final SessionService sessionService;
    private final MessageService messageService;
    private final DeepSeekClient deepSeekClient;
    private final DeepSeekProperties deepSeekProperties;
    private final ObjectMapper objectMapper;

    private final ExecutorService executor = Executors.newCachedThreadPool();

    public SseEmitter stream(Long sessionId, String content) {
        sessionService.require(sessionId);

        // 先落库用户消息
        messageService.save(sessionId, "user", content, null, null, null, null, null);
        // 未命名会话自动用首条消息命名，并刷新会话活跃时间
        sessionService.onMessage(sessionId, content);

        SseEmitter emitter = new SseEmitter(0L);
        executor.execute(() -> handle(emitter, sessionId));
        return emitter;
    }

    private void handle(SseEmitter emitter, Long sessionId) {
        long start = System.currentTimeMillis();
        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        List<Map<String, Object>> steps = new ArrayList<>();
        AtomicReference<Map<String, Object>> usage = new AtomicReference<>();
        AtomicBoolean reasoningStarted = new AtomicBoolean(false);
        AtomicBoolean messageStarted = new AtomicBoolean(false);
        AtomicLong firstTokenAt = new AtomicLong(-1);
        try {
            List<Map<String, String>> messages = messageService.buildLlmMessages(sessionId);
            deepSeekClient.streamChat(
                    messages,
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
                                if (reasoningStarted.get() && !messageStarted.get()) {
                                    flushReasoning(emitter, steps, reasoningBuf);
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
                    usage::set);

            // 思考已开始但没有正文（或思考在结尾），收尾补发
            if (reasoningStarted.get() && !messageStarted.get()) {
                flushReasoning(emitter, steps, reasoningBuf);
                send(emitter, "reasoning_end", Map.of());
                messageStarted.set(true);
                send(emitter, "message_start", Map.of());
            }

            long totalMs = System.currentTimeMillis() - start;
            String content = contentBuf.toString();
            Map<String, Object> statsMap = buildStats(usage.get(), start, firstTokenAt.get(), steps.size(), totalMs);
            String reasoningJson = steps.isEmpty()
                    ? null
                    : objectMapper.writeValueAsString(
                            Map.of("summary", "思考 " + steps.size() + " 步 · " + formatSec(totalMs), "steps", steps));

            ChatMessage assistantMsg = messageService.save(
                    sessionId,
                    "assistant",
                    content.isBlank() ? "（模型未返回内容）" : content,
                    deepSeekProperties.getModel(),
                    reasoningJson,
                    null,
                    objectMapper.writeValueAsString(statsMap),
                    null);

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

    /** 依据真实 usage 与耗时生成会话统计。 */
    private Map<String, Object> buildStats(
            Map<String, Object> usage, long start, long firstTokenAt, int steps, long totalMs) {
        long inputTokens = longOf(usage, "prompt_tokens");
        long outputTokens = longOf(usage, "completion_tokens");
        long cacheHit = longOf(usage, "prompt_cache_hit_tokens");
        long cacheMiss = longOf(usage, "prompt_cache_miss_tokens");
        double totalSec = Math.max(totalMs, 1) / 1000.0;
        long firstTokenMs = firstTokenAt > 0 ? firstTokenAt - start : totalMs;
        String cacheHitPct =
                cacheHit + cacheMiss > 0 ? Math.round(cacheHit * 100.0 / (cacheHit + cacheMiss)) + "%" : "0%";

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("turns", 1);
        stats.put("steps", steps);
        stats.put("llmTime", formatSec(totalMs));
        stats.put("toolTime", "0.0s");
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
