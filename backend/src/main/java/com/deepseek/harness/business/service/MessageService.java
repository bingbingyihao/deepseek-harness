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

    /** 会话消息列表（按发送顺序）。 */
    public List<MessageVO> listBySession(Long sessionId) {
        return messageMapper
                .selectList(new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .orderByAsc(ChatMessage::getId))
                .stream()
                .map(this::toVO)
                .toList();
    }

    /** 保存一条消息并返回回填主键后的实体。 */
    public ChatMessage save(
            Long sessionId,
            String role,
            String content,
            String model,
            String reasoning,
            String tools,
            String stats,
            String deliverables) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setModel(model);
        message.setReasoning(reasoning);
        message.setTools(tools);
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
     * <p>包含系统提示与最近 40 条 user/assistant 消息（已含本次新写入的用户消息），
     * 仅取 role/content，忽略 reasoning / tools 等展示字段。
     */
    public List<Map<String, String>> buildLlmMessages(Long sessionId) {
        List<ChatMessage> history = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByAsc(ChatMessage::getId));
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        List<ChatMessage> tail = history.size() > 40 ? history.subList(history.size() - 40, history.size()) : history;
        for (ChatMessage m : tail) {
            if (!"user".equals(m.getRole()) && !"assistant".equals(m.getRole())) {
                continue;
            }
            if (m.getContent() == null || m.getContent().isBlank()) {
                continue;
            }
            messages.add(Map.of("role", m.getRole(), "content", m.getContent()));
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
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            log.warn("解析消息 JSON 失败: {}", e.getMessage());
            return null;
        }
    }
}
