package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.deepseek.harness.common.BizException;

/**
 * 按用户隔离的查询条件与归属校验（把重复的样板收在一处）。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>隔离要点重复出现在十来个服务里。每处各写一遍的结果必然是漂移 ——
 * 有的地方写 {@code eq}、有的地方忘了拼条件、有的把「我的」和「我能用的」搞混。
 * 这个类的目的就是让「拼条件」只有一份实现。
 *
 * <h2>两种语义，必须区分清楚</h2>
 *
 * <table border="1">
 *   <caption>查询语义</caption>
 *   <tr><th>方法</th><th>生成的 SQL</th><th>用在哪</th></tr>
 *   <tr>
 *     <td>{@link #mine}</td>
 *     <td>{@code user_id = ?}</td>
 *     <td><b>写操作前</b>的归属校验、以及「我的列表」</td>
 *   </tr>
 *   <tr>
 *     <td>{@link #owned}</td>
 *     <td>{@code (user_id = ? OR user_id IS NULL)}</td>
 *     <td><b>运行期兜底</b>：用户没配过就沿用历史全局行</td>
 *   </tr>
 * </table>
 *
 * <p><b>绝不能把 IS NULL 混进写操作的校验</b>：那等于允许用户改历史全局行，
 * 进而改掉所有人的默认配置。{@code ProviderService} 里已经踩过这个坑
 * （注释：「只改自己的提供商，共享行是所有人的默认」）。
 *
 * <h2>{@code userId == null} 表示「不过滤」</h2>
 *
 * <p>内部链路（对话运行时、迁移脚本、后台统计）没有用户上下文，需要看到全部数据。
 * 用 {@code null} 表达这个意图，而不是再加一个 boolean 开关 ——
 * 调用点一眼就能看出「我传了 userId 就是在做隔离」。
 *
 * <h2>归属不符一律 404，不 403</h2>
 *
 * <p>403 等于承认「这条数据存在」，可以被用来枚举 id；
 * 404 与「真的不存在」不可区分，不泄漏任何信息。
 * 这与 {@code SessionService#require(Long, Long)} 的既有约定一致。
 */
public final class Ownership {

    private Ownership() {}

    /**
     * 「我的」：{@code user_id = ?}。
     *
     * <p>userId 为 null 时不加条件（内部链路）。
     */
    public static <T> void mine(LambdaQueryWrapper<T> wrapper, SFunction<T, Long> userIdColumn, Long userId) {
        if (userId != null) {
            wrapper.eq(userIdColumn, userId);
        }
    }

    /**
     * 「我能用的」：{@code (user_id = ? OR user_id IS NULL)}。
     *
     * <p>用于运行期兜底 —— 用户没配过自己的，就沿用历史全局行，
     * 保证升级后界面不会突然变空（与 {@code ConfigService} 的既有行为一致）。
     *
     * <p>userId 为 null 时不加条件（内部链路）。
     */
    public static <T> void owned(LambdaQueryWrapper<T> wrapper, SFunction<T, Long> userIdColumn, Long userId) {
        if (userId == null) {
            return;
        }
        wrapper.and(w -> w.eq(userIdColumn, userId).or().isNull(userIdColumn));
    }

    /**
     * 校验某条数据是否属于该用户，不属于则抛 404。
     *
     * @param actualOwnerId 该行实际的 user_id（可为 null，表示历史数据）
     * @param ownerId 当前用户 id；null 表示不校验（内部链路）
     * @param notFoundMessage 404 的文案（不要带上「属于别人」这种信息）
     */
    public static void assertOwned(Long actualOwnerId, Long ownerId, String notFoundMessage) {
        if (ownerId == null) {
            return;
        }
        if (!ownerId.equals(actualOwnerId)) {
            // 刻意用 404：403 会泄漏「这条存在，只是不是你的」
            throw new BizException(404, notFoundMessage);
        }
    }
}
