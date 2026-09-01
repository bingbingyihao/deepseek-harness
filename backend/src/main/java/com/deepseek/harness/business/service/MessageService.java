package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 消息服务。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MessageService {

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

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
     * <p>未接入真实模型前按消息条数线性估算；接入真实模型后改为从上下文窗口实时统计。
     */
    public ContextVO getContext(Long sessionId) {
        long count = messageMapper.selectCount(
                new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, sessionId));
        double used = Math.round((2.0 + count * 0.4) * 10) / 10.0;
        return new ContextVO(used, 128);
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
