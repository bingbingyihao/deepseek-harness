package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 会话实体。 */
@Data
@TableName("chat_session")
public class ChatSession {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 会话唯一标识（URL 中使用）。 */
    private String uuid;

    private Long workspaceId;

    private String title;

    private Boolean active;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
