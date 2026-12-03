package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 系统用户实体（登录与后台管理用）。
 *
 * <p><b>与「用户端会话」的关系</b>：当前版本用户端<b>不区分使用人</b>——所有人登录后
 * 看到的是同一个会话列表。这不是疏忽，而是刻意取舍：{@code chat_session} 等表没有
 * {@code user_id}，要加就得改所有既有查询与索引，影响面远大于收益。
 * 本表当前只承担两件事：<b>能不能进来</b>（登录）与<b>谁是管理员</b>（后台权限）。
 *
 * <p>少数需要区分人的地方靠 {@code token_usage.user_id} 这类「发起人快照」实现，
 * 只服务后台统计，不反过来约束用户端行为。
 */
@Data
@TableName("sys_user")
public class SysUser {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 登录名（唯一；库的排序规则大小写不敏感，'Admin' 与 'admin' 视为同一账号）。 */
    private String username;

    /**
     * 口令的 BCrypt 摘要。
     *
     * <p>只在登录校验时被读取；任何接口都不得把它放进响应（见 {@code UserVO} 刻意不含此字段）。
     */
    private String passwordHash;

    /** 显示名；为空时前端展示 username。 */
    private String displayName;

    /** 角色：{@link #ROLE_ADMIN} 可进后台，{@link #ROLE_USER} 只能用用户端。 */
    private String role;

    /** 状态：1 启用 / 0 停用。停用的账号登录会被直接拒绝（而不是登录后再拦）。 */
    private Integer status;

    /** 备注（管理员填写用途说明，便于辨认账号）。 */
    private String remark;

    private LocalDateTime lastLoginAt;

    /**
     * 令牌版本：改密 / 重置口令时 +1。
     *
     * <p><b>为什么需要它</b>：令牌是无状态的签名串，服务端不存会话记录，
     * 因此「改完口令让旧令牌立刻失效」没法靠「删令牌」实现。
     * 做法是把版本号编进令牌载荷，校验时与库里的值比对：
     * 口令一改、版本 +1，所有旧令牌（带着老版本号）立刻对不上，自然失效。
     *
     * <p>这是无状态令牌下最轻量的「强制下线」手段：不引入令牌黑名单表，
     * 代价只有校验时多读一个字段（本来就要回库查状态）。
     *
     * <p>为空时按 0 处理（历史数据没有这一列/未填值，不能让任何人都登不进去）。
     */
    private Integer tokenVersion;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public static final String ROLE_ADMIN = "admin";
    public static final String ROLE_USER = "user";

    public static final int STATUS_ENABLED = 1;
    public static final int STATUS_DISABLED = 0;

    /** 是否启用状态。用 {@code Integer} 包装类型的空值（历史数据/新建未填）按启用处理，避免误锁人。 */
    public boolean isEnabled() {
        return status == null || status == STATUS_ENABLED;
    }

    /** 是否管理员。用 equals 而非 == 比较字符串内容；null 一律视为非管理员（fail-closed）。 */
    public boolean isAdmin() {
        return ROLE_ADMIN.equals(role);
    }

    /**
     * 当前令牌版本（null 按 0 处理）。
     *
     * <p>历史数据这一列可能为 NULL（老库没执行迁移语句），
     * 若直接拆箱会 NPE 导致所有人登录失效——这里统一兜底成 0。
     */
    public int tokenVersionOrZero() {
        return tokenVersion == null ? 0 : tokenVersion;
    }
}
