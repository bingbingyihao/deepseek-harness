package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 群成员（组长或帮手）。
 *
 * <p><b>角色是数据，不是代码</b>。早期实现的成员来自写死的角色表，于是每建一个群都是
 * 「需求收集师 / 需求分析师 / 代码落地师 / 测试师 / 部署师 / 验收师 / 客户反馈师」这 8 顶帽子，
 * 跟用户实际要做的事毫无关系。现在这一行由组长在规划时点名创建：
 * 展示名、头像、职责、工作要点全部落在本表，代码里不再有角色清单。
 *
 * <p>每个成员仍持有一个隐藏会话（{@link #sessionId}），让它的模型调用与工具执行复用既有链路；
 * 但工作区（{@link #workspaceId}）指向<b>群目录</b>而非私有沙箱——所有角色在同一张桌子上干活，
 * 谁写的文件别人都能看见，不再需要「后端中转复制产物」那套机制。
 */
@Data
@TableName("team_member")
public class TeamMember {

    /** 成员类别：组长（唯一，负责调度）。 */
    public static final String KIND_MANAGER = "manager";

    /** 成员类别：帮手（干活的人）。 */
    public static final String KIND_WORKER = "worker";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    /** 角色标识：组长固定为 manager，帮手由后端生成 r1/r2…（天然无注入面）。 */
    private String roleKey;

    /** 成员类别：manager / worker。 */
    private String roleKind;

    private String displayName;

    /** 头像字符（emoji；不用图片资源，省一套静态文件）。 */
    private String emoji;

    /** 一句话职责（成员列表与派活上下文里展示）。 */
    private String duty;

    /** 工作要点（作为该成员的系统提示）。空=不带专门提示，按通用方式干活。 */
    private String rolePrompt;

    /** 该成员的隐藏会话 id（chat_session.id）。 */
    private Long sessionId;

    /** 工作区 id（workspace.id）：指向群目录，全群共用。 */
    private Long workspaceId;

    /** 该成员使用的模型（空=跟随全局当前提供商）。 */
    private String model;

    /** 运行状态：idle 空闲 / working 干活中 / error 上次失败。 */
    private String status;

    /** 是否参与调度：1 是 / 0 否（停用的成员不会被派活）。 */
    private Integer enabled;

    private Integer sortOrder;

    private LocalDateTime createdAt;

    /** 便捷判断：该成员当前是否可被派活。 */
    public boolean available() {
        return enabled != null && enabled == 1;
    }

    /** 是否为组长。 */
    public boolean isManager() {
        return KIND_MANAGER.equals(roleKind);
    }
}
