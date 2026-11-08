package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 群消息实体（整个群的统一上下文）。
 *
 * <p>role 取值除用户/组长/成员/系统外，新增 {@link #ROLE_PLAN}：
 * 计划卡是一类独立消息，前端把它渲染成醒目的卡片而不是普通气泡。
 * 早期实现把计划塞进消息 meta，结果是「计划卡」在刷新后变成一条普通文字，看不出是进度。
 */
@Data
@TableName("team_message")
public class TeamMessage {

    /** 用户发言。 */
    public static final String ROLE_USER = "user";

    /** 组长（核心 agent）发言。 */
    public static final String ROLE_MANAGER = "manager";

    /** 成员（帮手）发言。 */
    public static final String ROLE_AGENT = "agent";

    /** 系统事件（建群、封存、错误等）。 */
    public static final String ROLE_SYSTEM = "system";

    /** 计划卡（组长拟定/更新计划，前端渲染为进度卡片）。 */
    public static final String ROLE_PLAN = "plan";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /** user / manager / agent / system / plan。 */
    private String role;

    private String senderRoleKey;

    private String senderName;

    private String content;

    /** 关联任务 id（成员的成果消息挂在其任务上）。 */
    private Long taskId;

    /** 附加信息 JSON（产物清单 / 任务状态 / 计划快照等）。 */
    private String meta;

    private LocalDateTime createdAt;
}
