package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 项目群成员（角色 agent）实体。
 *
 * <p>关键点：每个角色持有自己的隐藏会话（{@link #sessionId}）与沙箱工作区（{@link #workspaceId}），
 * 因此 agent 的模型调用与工具执行全部走既有链路，文件/命令类工具被
 * {@code ToolContext} 天然限制在沙箱目录内，不需要为群聊另做一套权限。
 */
@Data
@TableName("team_member")
public class TeamMember {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /** 角色标识（见 TeamRoles）。 */
    private String roleKey;

    private String displayName;

    /** 该角色专属的隐藏会话 id（chat_session.id）。 */
    private Long sessionId;

    /** 该角色沙箱工作区 id（workspace.id）。 */
    private Long workspaceId;

    /** 沙箱目录绝对路径（冗余，便于展示与清理）。 */
    private String sandboxPath;

    /** 该角色使用的模型（空=跟随全局当前提供商）。 */
    private String model;

    /** 该角色的权限（空=用角色默认权限）。 */
    private String permission;

    /** 运行状态：idle 空闲 / working 干活中 / error 上次失败。 */
    private String status;

    /** 是否参与调度：1 是 / 0 否。 */
    private Integer enabled;

    private Integer sortOrder;

    private LocalDateTime createdAt;

    /** 便捷判断：该成员当前是否可被派活。 */
    public boolean available() {
        return enabled != null && enabled == 1;
    }
}
