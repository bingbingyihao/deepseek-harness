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

    /**
     * 归属人 id（sys_user.id）。
     *
     * <p>用户端只能看到自己的会话，管理员在后台也只能看到自己的——这是本字段存在的唯一理由。
     * 其余（设置、执行、模型等）仍是全局共享的，不按人区分。
     *
     * <p><b>允许为 null</b>：升级前已存在的会话没有归属人。把它们一律划给某个账号等于篡改历史，
     * 因此保持 null，并让 {@code user_id = ?} 这类条件天然匹配不到它们——即对所有人不可见，
     * 只能由管理员在后台显式认领（见 AdminSessionController#assignOwner）。
     */
    private Long userId;

    private Long workspaceId;

    private String title;

    /** 会话级权限覆盖（合法取值见 Permissions）；为空表示跟随全局配置（app_config.permission）。 */
    private String permission;

    /**
     * 会话绑定的远程服务器 id（会话级，<b>不接受模型传参</b>）。
     *
     * <p>刻意为会话级而非「全局 active」：否则同时开两个会话操作不同服务器会串台
     * （A 会话正在排查生产，B 会话切了测试机，A 的命令就打到 B 的机器上）。
     * 为空表示未绑定——此时 ssh_* 工具一律拒绝执行（fail-closed）。
     */
    private Long serverId;

    /**
     * 所属 Agent id（{@code agent.id}）；{@code null} 表示管理模式的普通会话。
     *
     * <p><b>这一列是「Agent 对话页」与「管理模式」两套界面互不越界的物理边界</b>：
     * 老页面的会话列表一律带 {@code agent_id IS NULL}，新页面一律带
     * {@code agent_id = ?}。任何一边漏了条件，另一边就会看到不该看的会话。
     *
     * <p>为什么不新建一套 {@code agent_session} 表：会话链路上的 SSE 网关、
     * 上下文压缩、版本快照、工具审批全部围绕 {@code chat_session.id} 展开（两千多行）。
     * 另起一张表等于把整条链路复制一遍，而复制品必然随时间走偏。
     */
    private Long agentId;

    /**
     * 软删除时间（null = 未删除）。
     *
     * <p>删除会话时只写这一列，消息原样保留：误删之后对话文字就真的没了，
     * 而文件还能从版本快照里找回——两者代价严重不对等，所以对话必须留一条退路。
     * 清空「最近删除」或超过保留期时才真正物理删除。
     */
    private LocalDateTime deletedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
