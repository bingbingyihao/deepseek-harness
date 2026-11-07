package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 项目群消息实体（整个群的统一上下文）。 */
@Data
@TableName("team_message")
public class TeamMessage {

    /** 用户发言。 */
    public static final String ROLE_USER = "user";

    /** 核心调度 agent（项目经理）发言。 */
    public static final String ROLE_MANAGER = "manager";

    /** 角色 agent 发言。 */
    public static final String ROLE_AGENT = "agent";

    /** 系统事件（建群、封存、错误等）。 */
    public static final String ROLE_SYSTEM = "system";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /** user / manager / agent / system。 */
    private String role;

    private String senderRoleKey;

    private String senderName;

    private String content;

    /** 关联任务 id（agent 的成果消息挂在其任务上）。 */
    private Long taskId;

    /** 附加信息 JSON（产物清单 / 错误原因等）。 */
    private String meta;

    private LocalDateTime createdAt;
}
