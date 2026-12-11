package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;

/**
 * 限流器的<b>进程内实现</b>：不依赖 Redis。
 *
 * <p>通过 {@code HARNESS_CACHE_TYPE=memory} 与 {@link com.deepseek.harness.business.session.MemorySessionStore}
 * 一起启用，用于「装不上 Redis」的单机/桌面场景。默认仍是 Redis。
 *
 * <h2>它与测试替身 {@code InMemoryRateLimiter} 的区别</h2>
 *
 * <p>测试替身（在 {@code src/test} 下）只关心「扣减/补充/重置」的语义，刻意不复刻 TTL、
 * 也不管内存增长。本类是<b>生产实现</b>，因此多了三件事：
 *
 * <ul>
 *   <li><b>key 数量上限</b>：限流 key 的数量等于「被限流的对象数」。攻击者扫段时
 *       IP 会不断变化，key 会持续增长——没有上限就是内存泄漏；</li>
 *   <li><b>过期清理</b>：桶在 {@code ttlMillis} 内没有活动即可丢弃（与 Redis 的 TTL 对齐）；</li>
 *   <li><b>并发名额的安全兜底</b>：名额计数必须有上限，漏释放时不能无限增长
 *       （Redis 版靠 TTL 兜底，这里靠重置时间戳）。</li>
 * </ul>
 *
 * <h2>语义差异</h2>
 *
 * <p>Redis 版把「时间」也放在 Redis 里（多实例时钟一致）。本实现取本机时钟，
 * 单机无影响；配合「不跨实例」这个前提，不存在时钟偏差问题。
 *
 * <p>重启后所有计数清零——这意味着<b>重启会把限流额度刷满</b>。
 * 攻击者若能触发重启就能重置计数，因此本模式不适合对外暴露的正式部署，
 * 启动日志会明确警告。
 */
@Slf4j
public class MemoryRateLimiter implements RateLimiter {

    /** 限流 key 总数上限：超过后按「最久未用」淘汰，而不是无限增长。 */
    private static final int MAX_KEYS = 100_000;

    /** 每写入多少次顺手清理一次过期桶。 */
    private static final int SWEEP_EVERY_WRITES = 256;

    /** 令牌桶：key → 桶状态 + 最后活动时间。 */
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    /** 并发名额：key → 占用数。 */
    private final Map<String, SlotCount> slots = new ConcurrentHashMap<>();

    private final HarnessProperties props;

    private final AtomicInteger writeCounter = new AtomicInteger();

    public MemoryRateLimiter(HarnessProperties props) {
        this.props = props;
    }

    @Override
    public Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost) {
        if (!props.getRateLimit().isEnabled()) {
            return Decision.allow(rule.capacity());
        }
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        long now = System.currentTimeMillis();
        Bucket bucket = bucketOf(rule, keySuffix, effective, now);
        // 与 Redis 的 Lua 脚本同一套数学：先补充、再扣减（见 TokenBucketState）
        boolean allowed = bucket.state.tryAcquire(effective, cost, now);
        bucket.lastTouchedMillis = now;
        int remaining = bucket.state.remaining();
        maybeSweep(now);
        return allowed ? Decision.allow(remaining) : Decision.deny(remaining, effective.retryAfterSeconds(remaining));
    }

    @Override
    public int peek(RateLimitRule rule, String keySuffix) {
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        long now = System.currentTimeMillis();
        Bucket bucket = buckets.get(RedisRateLimiter.key(rule, keySuffix));
        if (bucket == null) {
            // 从未被限流过：等价于满桶。不创建条目——peek 不该产生状态。
            return effective.capacity();
        }
        // 注意：这里调用 refill 会推进时间戳，与 Redis 版 PEEK 脚本保持一致
        bucket.state.refill(effective, now);
        bucket.lastTouchedMillis = now;
        return bucket.state.remaining();
    }

    @Override
    public void reset(RateLimitRule rule, String keySuffix) {
        buckets.remove(RedisRateLimiter.key(rule, keySuffix));
    }

    @Override
    public boolean acquireSlot(RateLimitRule rule, String keySuffix) {
        if (!props.getRateLimit().isEnabled()) {
            return true;
        }
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        long now = System.currentTimeMillis();
        String key = RedisRateLimiter.key(rule, keySuffix);
        boolean[] acquired = {false};
        // compute 保证「读-判-写」原子：并发下不会超发名额
        slots.compute(key, (k, current) -> {
            SlotCount count = current;
            // 超时兜底：名额条目本身也带过期时间，防止漏释放导致永久占位
            if (count != null && now - count.lastTouchedMillis > effective.ttlMillis()) {
                count = null; // 视为早已释放
            }
            int used = count == null ? 0 : count.used;
            if (used >= effective.capacity()) {
                return count; // 已达上限，保持不变
            }
            acquired[0] = true;
            SlotCount next = count == null ? new SlotCount() : count;
            next.used = used + 1;
            next.lastTouchedMillis = now;
            return next;
        });
        return acquired[0];
    }

    @Override
    public void releaseSlot(RateLimitRule rule, String keySuffix) {
        String key = RedisRateLimiter.key(rule, keySuffix);
        slots.computeIfPresent(key, (k, count) -> {
            count.used--;
            count.lastTouchedMillis = System.currentTimeMillis();
            // 归零就删条目，避免空对象堆积（与 Redis 版删空 key 一致）
            return count.used <= 0 ? null : count;
        });
    }

    /** 当前占用的名额数（测试与排障用）。 */
    public int slotCount(RateLimitRule rule, String keySuffix) {
        SlotCount count = slots.get(RedisRateLimiter.key(rule, keySuffix));
        return count == null ? 0 : count.used;
    }

    /** 当前持有的限流 key 数量（排障用：异常增大多半是被扫段了）。 */
    public int bucketCount() {
        return buckets.size();
    }

    /**
     * 取桶，不存在则新建。
     *
     * <p>新建前先看 key 数量是否触顶：触顶时先清理过期项，仍然触顶就按「最久未用」
     * 淘汰一个——限流是保护性功能，宁可让个别对象短暂重置额度，
     * 也不能让 Map 无限增长把进程拖垮。
     */
    private Bucket bucketOf(RateLimitRule rule, String keySuffix, RateLimitRule effective, long now) {
        String key = RedisRateLimiter.key(rule, keySuffix);
        Bucket existing = buckets.get(key);
        if (existing != null) {
            return existing;
        }
        if (buckets.size() >= MAX_KEYS) {
            sweepExpired(now, effective);
            if (buckets.size() >= MAX_KEYS) {
                evictOldest();
            }
        }
        return buckets.computeIfAbsent(key, k -> new Bucket(new TokenBucketState(effective.capacity(), now), now));
    }

    /** 清理超过 TTL 未活动的桶（与 Redis 的 key 过期对齐）。 */
    private int sweepExpired(long now, RateLimitRule effective) {
        int before = buckets.size();
        buckets.entrySet().removeIf(e -> now - e.getValue().lastTouchedMillis > effective.ttlMillis());
        int removed = before - buckets.size();
        if (removed > 0) {
            log.debug("[限流] 内存实现清理了 {} 个过期桶，剩余 {}", removed, buckets.size());
        }
        return removed;
    }

    /**
     * 写入计数触发的周期性清理。
     *
     * <p>用「所有规则里最长的 TTL」作为统一判据：这里做的是<b>保守回收</b>——
     * 多留一会儿只会多占一点内存，不影响正确性（每次访问仍按各自规则的 TTL 精确判定）。
     * 精确清理在 {@link #sweepExpired}（key 数量触顶时调用）。
     */
    private void maybeSweep(long now) {
        if (writeCounter.incrementAndGet() % SWEEP_EVERY_WRITES != 0 || buckets.isEmpty()) {
            return;
        }
        long maxTtl = java.util.Arrays.stream(RateLimitRules.all())
                .mapToLong(r -> r.scaled(props.getRateLimit().getMultiplier()).ttlMillis())
                .max()
                .orElse(0L);
        if (maxTtl <= 0) {
            return;
        }
        int before = buckets.size();
        buckets.entrySet().removeIf(e -> now - e.getValue().lastTouchedMillis > maxTtl);
        int removed = before - buckets.size();
        if (removed > 0) {
            log.debug("[限流] 内存实现清理了 {} 个过期桶，剩余 {}", removed, buckets.size());
        }
    }

    /** 淘汰最久未活动的桶，为 key 数量兜底。 */
    private void evictOldest() {
        buckets.entrySet().stream()
                .min(java.util.Comparator.comparingLong(e -> e.getValue().lastTouchedMillis))
                .map(Map.Entry::getKey)
                .ifPresent(oldest -> {
                    buckets.remove(oldest);
                    log.warn("[限流] 内存实现的限流 key 已达上限 {}，淘汰最久未用的条目 {}", MAX_KEYS, oldest);
                });
    }

    /** 桶 + 最后活动时间。 */
    private static final class Bucket {

        private final TokenBucketState state;

        private volatile long lastTouchedMillis;

        private Bucket(TokenBucketState state, long lastTouchedMillis) {
            this.state = state;
            this.lastTouchedMillis = lastTouchedMillis;
        }
    }

    /** 并发名额计数。 */
    private static final class SlotCount {

        private int used;

        private volatile long lastTouchedMillis;
    }
}
