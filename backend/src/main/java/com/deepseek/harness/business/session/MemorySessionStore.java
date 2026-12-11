package com.deepseek.harness.business.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;

/**
 * 会话存储的<b>进程内实现</b>：不依赖 Redis。
 *
 * <h2>什么时候用它</h2>
 *
 * <p>当部署环境装不上 Redis 时（单机桌面版、内网受限机器、只想先把系统跑起来），
 * 通过 {@code HARNESS_CACHE_TYPE=memory} 显式启用。默认仍是 Redis。
 *
 * <h2>与 Redis 实现的语义差异（必须知道）</h2>
 *
 * <table border="1">
 *   <caption>语义对比</caption>
 *   <tr><th>行为</th><th>Redis 实现</th><th>本实现</th></tr>
 *   <tr><td>重启后登录态</td><td>保留</td><td><b>全部丢失</b>（所有人需重新登录）</td></tr>
 *   <tr><td>多实例部署</td><td>共享</td><td><b>不共享</b>（各实例只认自己的会话）</td></tr>
 *   <tr><td>登出 / 强制下线</td><td>生效</td><td>生效（仅当前进程）</td></tr>
 *   <tr><td>TTL 过期</td><td>由 Redis 负责</td><td>写入时检查 + 定期清理</td></tr>
 * </table>
 *
 * <p>正因为前两条差异，这个实现<b>不会</b>在「连不上 Redis」时自动启用——
 * 静默降级会让「限流计数」和「登录会话」在无人察觉的情况下变成进程内的，
 * 而那恰好是当初引入 Redis 要解决的问题。必须由部署方显式声明。
 *
 * <h2>故障语义与接口契约保持一致</h2>
 *
 * <p>{@link #find} 必须区分「确认不存在」（返回 {@code null} → 401）与
 * 「无法确认」（抛 {@link SessionStoreUnavailableException} → 503）。
 * 内存实现不会出现「无法确认」的情况——本地 Map 要么有要么没有，
 * 因此这里<b>永不抛</b> {@code SessionStoreUnavailableException}，
 * 调用方现有的 503 分支自然不会触发。这正是「内存模式更简单」的体现，
 * 而不是遗漏。
 */
@Slf4j
public class MemorySessionStore implements SessionStore {

    /**
     * 会话表：sid → 带过期时间的记录。
     *
     * <p>用 {@link ConcurrentHashMap} 而不是考虑淘汰策略：会话条数等于「在线人数」，
     * 单机场景下量级很小（几百到几千），且每条都有 TTL，过期即删。
     * 相比引入 Caffeine 之类的依赖，手写 TTL 更透明、也少一个依赖。
     */
    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();

    /** 用户索引：userId → (sid 集合)。「按用户强制下线」靠它枚举。 */
    private final Map<Long, java.util.Set<String>> index = new ConcurrentHashMap<>();

    /**
     * 容量上限：防止异常场景（例如脚本疯狂登录）把内存吃满。
     *
     * <p>取一个远大于正常在线人数的值。触顶后<b>先清过期项</b>，仍超限则拒绝新建，
     * 抛「存储不可用」——让登录侧返回 503 而不是把进程拖垮（OOM 会连带
     * 正在进行的对话一起崩掉，代价高得多）。
     */
    private static final int MAX_SESSIONS = 50_000;

    /**
     * 清理间隔：每写入多少次顺手扫一遍过期项。
     *
     * <p>不做定时线程：本类没有生命周期管理需求，而「写时顺带清理」已经足够
     * ——过期会话的残留只影响内存，不影响正确性（{@link #find} 也会判过期）。
     * 用计数触发而不是每次都扫，避免 O(n) 扫描摊到每个请求上。
     */
    private static final int SWEEP_EVERY_WRITES = 256;

    private final java.util.concurrent.atomic.AtomicInteger writeCounter =
            new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public SessionRecord create(String sid, Long userId, String username, int tokenVersion, long ttlMillis) {
        long now = System.currentTimeMillis();
        if (sessions.size() >= MAX_SESSIONS) {
            // 先尝试回收过期项；仍不够就明确失败（fail-closed，绝不静默丢弃旧会话）
            sweepExpired(now);
            if (sessions.size() >= MAX_SESSIONS) {
                throw new SessionStoreUnavailableException("内存会话数已达上限 " + MAX_SESSIONS + "，拒绝新建会话（请检查是否异常登录）", null);
            }
        }
        long expiresAt = now + Math.max(ttlMillis, 0);
        sessions.put(sid, new Entry(new SessionRecord(sid, userId, username, tokenVersion, now, now), expiresAt));
        index.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(sid);
        maybeSweep(now);
        return sessions.get(sid).record;
    }

    @Override
    public SessionRecord find(String sid) {
        if (sid == null || sid.isBlank()) {
            return null;
        }
        Entry entry = sessions.get(sid);
        if (entry == null) {
            // 确认不存在（从未签发 / 已登出 / 已被强制下线）→ 调用方按 401 处理
            return null;
        }
        if (entry.isExpired(System.currentTimeMillis())) {
            // 过期等同于不存在：顺手清掉，避免残留
            revoke(sid);
            return null;
        }
        return entry.record;
    }

    @Override
    public void touch(String sid, long ttlMillis, double renewThreshold) {
        if (sid == null || sid.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Entry entry = sessions.get(sid);
        if (entry == null || entry.isExpired(now)) {
            return;
        }
        // 与 Redis 版一致：只在剩余 TTL 低于阈值时才续期，避免每个请求都写
        boolean renew = renewThreshold > 0 && entry.remainingMillis(now) < ttlMillis * renewThreshold;
        long newExpiry = renew ? now + Math.max(ttlMillis, 0) : entry.expiresAt;
        // 原子替换：用 compute 判断条目是否还是同一份，避免覆盖并发 revoke
        sessions.computeIfPresent(
                sid, (k, current) -> current == entry ? new Entry(current.record.touched(now), newExpiry) : current);
    }

    @Override
    public void revoke(String sid) {
        if (sid == null || sid.isBlank()) {
            return;
        }
        Entry removed = sessions.remove(sid);
        if (removed == null) {
            return;
        }
        Long userId = removed.record.userId();
        if (userId == null) {
            return;
        }
        index.computeIfPresent(userId, (k, set) -> {
            set.remove(sid);
            // 索引空了就整个删掉，避免空集合堆积（与 Redis 版删空 Set 的行为一致）
            return set.isEmpty() ? null : set;
        });
    }

    @Override
    public int revokeAllOfUser(Long userId) {
        if (userId == null) {
            return 0;
        }
        java.util.Set<String> sids = index.remove(userId);
        if (sids == null || sids.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (String sid : sids) {
            if (sessions.remove(sid) != null) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public List<String> listOfUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        java.util.Set<String> sids = index.get(userId);
        if (sids == null || sids.isEmpty()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<String> alive = new ArrayList<>(sids.size());
        for (String sid : sids) {
            Entry entry = sessions.get(sid);
            // 只返回未过期的：索引可能残留已过期但尚未被 sweep 的 sid
            if (entry != null && !entry.isExpired(now)) {
                alive.add(sid);
            }
        }
        return alive;
    }

    /** 当前会话条数（测试与启动日志用）。 */
    public int size() {
        return sessions.size();
    }

    /**
     * 清理全部过期会话。
     *
     * <p>公开是为了让单测能直接验证「过期即不可见」，也便于将来接入定时任务。
     */
    public int sweepExpired(long nowMillis) {
        int before = sessions.size();
        for (Map.Entry<String, Entry> e : sessions.entrySet()) {
            if (e.getValue().isExpired(nowMillis)) {
                revoke(e.getKey());
            }
        }
        int removed = before - sessions.size();
        if (removed > 0) {
            log.debug("[会话] 内存存储清理了 {} 条过期会话，剩余 {}", removed, sessions.size());
        }
        return removed;
    }

    private void maybeSweep(long now) {
        if (writeCounter.incrementAndGet() % SWEEP_EVERY_WRITES == 0) {
            sweepExpired(now);
        }
    }

    /** 会话记录 + 过期时间。 */
    private static final class Entry {

        private final SessionRecord record;

        private final long expiresAt;

        private Entry(SessionRecord record, long expiresAt) {
            this.record = record;
            this.expiresAt = expiresAt;
        }

        private boolean isExpired(long nowMillis) {
            return nowMillis >= expiresAt;
        }

        private long remainingMillis(long nowMillis) {
            return Math.max(expiresAt - nowMillis, 0);
        }
    }
}
