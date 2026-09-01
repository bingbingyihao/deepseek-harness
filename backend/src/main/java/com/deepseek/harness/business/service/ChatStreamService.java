package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 对话流式服务。
 *
 * <p>接收用户消息后生成模拟回复，并按 SSE 事件序列推送：
 * reasoning_start → reasoning_step ×N → reasoning_end → tool ×N → message_start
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
    private final ReplyGenerator replyGenerator;
    private final ObjectMapper objectMapper;

    private final ExecutorService executor = Executors.newCachedThreadPool();

    public SseEmitter stream(Long sessionId, String content) {
        sessionService.require(sessionId);

        // 先落库用户消息
        messageService.save(sessionId, "user", content, null, null, null, null, null);

        // 生成并落库助手消息
        ReplyGenerator.GeneratedReply reply = replyGenerator.generate(content);
        ChatMessage assistantMsg = messageService.save(
                sessionId,
                "assistant",
                reply.getContent(),
                "deepseek-v4.1",
                write(reply.getReasoning()),
                write(reply.getTools()),
                write(reply.getStats()),
                write(reply.getDeliverables()));

        SseEmitter emitter = new SseEmitter(0L);
        executor.execute(() -> emit(emitter, reply, assistantMsg.getId()));
        return emitter;
    }

    private void emit(SseEmitter emitter, ReplyGenerator.GeneratedReply reply, Long messageId) {
        try {
            Thread.sleep(400);
            send(
                    emitter,
                    "reasoning_start",
                    Map.of("summary", reply.getReasoning().get("summary")));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> steps =
                    (List<Map<String, Object>>) reply.getReasoning().get("steps");
            for (int i = 0; i < steps.size(); i++) {
                Thread.sleep(120);
                Map<String, Object> step = steps.get(i);
                send(
                        emitter,
                        "reasoning_step",
                        Map.of("index", i, "title", step.get("title"), "detail", step.get("detail")));
            }
            send(emitter, "reasoning_end", Map.of());
            if (reply.getTools() != null) {
                for (Map<String, Object> tool : reply.getTools()) {
                    Thread.sleep(120);
                    send(emitter, "tool", tool);
                }
            }
            send(emitter, "message_start", Map.of());
            for (String chunk : reply.getChunks()) {
                Thread.sleep(60);
                send(emitter, "message_delta", Map.of("text", chunk));
            }
            send(emitter, "stats", reply.getStats());
            send(emitter, "done", Map.of("messageId", messageId));
            emitter.complete();
        } catch (Exception e) {
            log.error("SSE 流式发送失败: {}", e.getMessage());
            try {
                send(emitter, "error", Map.of("message", "流式响应异常"));
                emitter.complete();
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
        }
    }

    private void send(SseEmitter emitter, String name, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data));
    }

    private String write(Object obj) {
        if (obj == null) return null;
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.warn("序列化消息字段失败: {}", e.getMessage());
            return null;
        }
    }
}
