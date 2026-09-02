package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 消息服务。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MessageService {

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** 模型调用时注入的系统提示。 */
    private static final String SYSTEM_PROMPT =
            "你是 DeepSeek Harness 的编程助手，擅长解答编程问题、分析代码与给出可执行方案。" + "回答使用中文，条理清晰，必要时给出代码示例与 markdown 结构。";

    private final MessageMapper messageMapper;
    private final ObjectMapper objectMapper;

    /**
     * 会话消息列表（按发送顺序），仅返回前端可展示的消息：
     * user 消息 + 最终 assistant 消息（不含 tool_calls 的中间轮次）。
     */
    public List<MessageVO> listBySession(Long sessionId) {
        return messageMapper
                .selectList(new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .and(w -> w.eq(ChatMessage::getRole, "user")
                                .or(q -> q.eq(ChatMessage::getRole, "assistant").isNull(ChatMessage::getToolCalls)))
                        .orderByAsc(ChatMessage::getId))
                .stream()
                .map(this::toVO)
                .toList();
    }

    /**
     * 保存一条消息并返回回填主键后的实体。
     *
     * @param toolCalls 含工具调用的 assistant 消息的 OpenAI tool_calls JSON（其余角色传 null）
     * @param toolCallId role=tool 时关联的 tool_call id（其余角色传 null）
     */
    public ChatMessage save(
            Long sessionId,
            String role,
            String content,
            String model,
            String reasoning,
            String tools,
            String stats,
            String deliverables,
            String toolCalls,
            String toolCallId) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setModel(model);
        message.setReasoning(reasoning);
        message.setTools(tools);
        message.setToolCalls(toolCalls);
        message.setToolCallId(toolCallId);
        message.setStats(stats);
        message.setDeliverables(deliverables);
        message.setCreatedAt(LocalDateTime.now());
        messageMapper.insert(message);
        return message;
    }

    /**
     * 上下文占用估算（单位 k tokens）。
     *
     * <p>按会话内全部消息（正文 + 思考过程 + 工具调用）的字符数估算 token 数，
     * 中英文混排按 2 字符 ≈ 1 token 取整；接入真实模型后可改为按窗口实时统计。
     */
    public ContextVO getContext(Long sessionId) {
        List<ChatMessage> messages = messageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, sessionId));
        long chars = 0;
        for (ChatMessage m : messages) {
            chars += len(m.getContent());
            chars += len(m.getReasoning());
            chars += len(m.getTools());
        }
        // 2 字符 ≈ 1 token，单位 k
        double used = Math.round(chars / 2.0 / 1000.0 * 10) / 10.0;
        return new ContextVO(used, 128);
    }

    private long len(String s) {
        return s == null ? 0 : s.length();
    }

    /**
     * 组装模型调用所需的消息列表（OpenAI 格式）。
     *
     * <p>包含系统提示与最近的历史消息（已含本次新写入的用户消息）。历史中保留工具调用轮次：
     * 含 tool_calls 的 assistant 消息原样透传，后续 role=tool 的消息作为工具结果回传，
     * 保证模型能"看到"上一轮它调用过哪些工具及结果。展示用的最终 assistant 消息只回传正文。
     */
    public List<Map<String, Object>> buildLlmMessages(Long sessionId) {
        List<ChatMessage> history = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByAsc(ChatMessage::getId));

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));

        // 截取尾部最多 100 条；为保证 assistant(tool_calls)+tool 成对完整，
        // 起始位置前移到一个 user 消息之后
        int start = Math.max(0, history.size() - 100);
        while (start > 0 && !"user".equals(history.get(start - 1).getRole())) {
            start--;
        }
        for (int i = start; i < history.size(); i++) {
            ChatMessage m = history.get(i);
            switch (m.getRole() == null ? "" : m.getRole()) {
                case "user" -> {
                    if (isBlank(m.getContent())) continue;
                    messages.add(Map.of("role", "user", "content", m.getContent()));
                }
                case "assistant" -> {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", "assistant");
                    msg.put("content", m.getContent() == null ? "" : m.getContent());
                    if (!isBlank(m.getToolCalls())) {
                        msg.put("tool_calls", parse(m.getToolCalls()));
                    }
                    messages.add(msg);
                }
                case "tool" -> messages.add(Map.of(
                        "role",
                        "tool",
                        "tool_call_id",
                        m.getToolCallId() == null ? "" : m.getToolCallId(),
                        "content",
                        m.getContent()));
                default -> {
                    // 未知角色忽略
                }
            }
        }
        return messages;
    }

    private MessageVO toVO(ChatMessage message) {
        return new MessageVO(
                message.getId(),
                message.getRole(),
                HHMM.format(message.getCreatedAt()),
                message.getModel(),
                message.getContent(),
                parseJson(message.getReasoning()),
                parseJson(message.getTools()),
                parseJson(message.getStats()),
                parseJson(message.getDeliverables()));
    }

    private Object parseJson(String json) {
        if (isBlank(json)) return null;
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            log.warn("解析消息 JSON 失败: {}", e.getMessage());
            return null;
        }
    }

    private Object parse(String json) {
        return parseJson(json);
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
