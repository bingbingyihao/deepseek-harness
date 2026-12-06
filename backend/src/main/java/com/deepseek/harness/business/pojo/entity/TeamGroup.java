package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 团队协作群实体。
 *
 * <p>它是一间「小组作战室」：一个群 = 一个共享工作目录 + 一位组长 + 若干帮手。
 * 早期实现里它带着 {@code current_stage}（requirement/design/code/…）这套开发流水线状态，
 * 现已去除——那正是「写论文却显示编码实现」的根源。
 * 现在群的进度是一条由组长自己拟定的计划（{@link #planJson}），而不是代码里的固定阶段。
 */
@Data
@TableName("team_group")
public class TeamGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 归属用户 id（sys_user.id）。
     *
     * <p><b>null 的语义</b>：历史数据（本分支之前写入的行）没有归属人。
     * 查询时统一用两种语义区分（见 docs/design/user-isolation/ 第二节）：
     *
     * <ul>
     *   <li>「我的」（写操作前校验归属）：{@code user_id = ?}，匹配不到 null；</li>
     *   <li>「我能用的」（运行期兜底）：{@code user_id = ? OR user_id IS NULL}。</li>
     * </ul>
     */
    private Long userId;

    /** 群唯一标识（URL 中使用）。 */
    private String uuid;

    private String title;

    /** 目标（用户建群时填写，可空；组长首次规划时会补全）。 */
    private String goal;

    /** 群工作目录（绝对路径）。所有角色共用这一个目录，不再有 per-role 沙箱。 */
    private String rootPath;

    /**
     * 组长拟定的计划（JSON：{@code {"goal":"...","milestones":[{"title":"","status":""}]}}）。
     *
     * <p>空表示还没规划过——此时用户的下一条消息会触发首次规划。
     */
    private String planJson;

    /** 计划最后一次更新时间（前端据此判断计划卡是否过期）。 */
    private LocalDateTime planUpdatedAt;

    /** 群状态：active 进行中 / archived 已封存（只读）。 */
    private String status;

    /** 群绑定的远程服务器 id（部署/远程操作环节用；空=未绑定）。 */
    private Long serverId;

    /**
     * 软删除时间（null = 未删除）。
     *
     * <p><b>为什么群也要软删除</b>：删群以前是物理删除——群记录、消息、任务、产物、
     * 成员、隐藏会话与工作目录一次性全清。一旦误删，连「恢复」的入口都不存在，
     * 而用户往往是在群跑到一半、产出了一堆文档表格之后才手滑点错。
     *
     * <p>与 {@code chat_session.deleted_at} 同一套语义：删除只打标记，进「最近删除」，
     * 由用户决定恢复还是彻底删除。
     *
     * <p><b>为什么不再把角色会话逐条放进回收站</b>：一个群有 9~10 个角色会话，
     * 若逐个展示，用户看到的是十几条「组长 / 帮手1 / 帮手2……」，
     * 而它们的群记录与工作目录是一体的——分开恢复必然得到一堆指向不存在目录的僵尸会话。
     * 正确粒度是「群作为一条记录」，恢复时整组一起回来。
     */
    private LocalDateTime deletedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
