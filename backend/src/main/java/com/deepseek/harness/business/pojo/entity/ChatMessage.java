package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 消息实体（reasoning / tools / stats / deliverables 为 JSON 字符串存储）。 */
@Data
@TableName("chat_message")
public class ChatMessage {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long sessionId;

    /** user / assistant / tool。 */
    private String role;

    private String content;

    private String model;

    private String reasoning;

    /** 展示用工具卡片 JSON 数组（最终 assistant 消息）。 */
    private String tools;

    /** OpenAI tool_calls JSON（含工具调用的 assistant 消息，用于历史重建）。 */
    private String toolCalls;

    /** tool 消息关联的 tool_call id。 */
    private String toolCallId;

    private String stats;

    private String deliverables;

    private LocalDateTime createdAt;
}
