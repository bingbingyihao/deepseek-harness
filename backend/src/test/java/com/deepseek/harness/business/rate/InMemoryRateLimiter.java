package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;

/**
 * 内存版限流器：<b>仅供单测</b>，生产不用。
 *
 * <p>存在的理由：CI 环境不一定有 Redis，但上层逻辑（拦截器、登录守卫）必须能测。
 * 用这个实现注入，就能验证「失败计数、成功清零、锁定、限额」等<b>业务语义</b>，
 * 而把「Lua 脚本与 Redis 交互是否正确」留给需要真实 Redis 的集成测试。
 *
 * <p><b>它刻意不复刻 Redis 的 TTL 行为</b>：单测关心的是「扣减/补充/重置」的语义，
 * key 过期属于 Redis 的职责，在这里模拟只会让测试变得脆弱。
 *
 * <p>注意：这是测试便捷类，<b>不要</b>在生产代码里启用它——
 * 进程内计数会「重启即清零」，正好是当初选择 Redis 要避开的那个问题。
 */
public class InMemoryRateLimiter implements RateLimiter {

    private final java.util.Map<String, TokenBucketState> buckets = new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.Map<String, Integer> slots = new java.util.concurrent.ConcurrentHashMap<>();

    private final HarnessProperties props;

    /** 可控时钟：让测试能精确推进时间，不依赖 Thread.sleep。 */
    private long nowMillis = 1_700_000_000_000L;

    public InMemoryRateLimiter() {
        this.props = new HarnessProperties();
    }

    public InMemoryRateLimiter(HarnessProperties props) {
        this.props = props;
    }

    /** 推进测试时钟（毫秒）。 */
    public void advanceMillis(long millis) {
        nowMillis += millis;
    }

    /** 把所有桶清空（模拟「重启后 Redis 也是空的」这类场景）。 */
    public void clearAll() {
        buckets.clear();
        slots.clear();
    }

    @Override
    public Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost) {
        if (!props.getRateLimit().isEnabled()) {
            return Decision.allow(rule.capacity());
        }
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        TokenBucketState bucket = bucketOf(effective, keySuffix);
        boolean allowed = bucket.tryAcquire(effective, cost, nowMillis);
        int remaining = bucket.remaining();
        if (allowed) {
            return Decision.allow(remaining);
        }
        return Decision.deny(remaining, effective.retryAfterSeconds(remaining));
    }

    @Override
    public int peek(RateLimitRule rule, String keySuffix) {
        RateLimitRule effective = rule.scaled(props.getRateLimit().getMultiplier());
        TokenBucketState bucket = bucketOf(effective, keySuffix);
        bucket.refill(effective, nowMillis);
        return bucket.remaining();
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
        String key = RedisRateLimiter.key(rule, keySuffix);
        // 必须用 compute 做「读-判-写」的原子操作。
        //
        // 这里踩过一个坑：最初写成 getOrDefault + replace(key, old, new)，
        // 而 ConcurrentHashMap#replace(k, old, new) 在 key **不存在**时恒为 false
        // （它要求当前确实映射到 old），于是循环永远拿不到名额 → 死循环。
        // 生产实现（Lua 的 INCR + 超限回滚）没有这个问题，但测试替身必须同样保证原子。
        boolean[] acquired = {false};
        slots.compute(key, (k, current) -> {
            int used = current == null ? 0 : current;
            if (used >= effective.capacity()) {
                return current; // 已达上限：保持不变
            }
            acquired[0] = true;
            return used + 1;
        });
        return acquired[0];
    }

    @Override
    public void releaseSlot(RateLimitRule rule, String keySuffix) {
        String key = RedisRateLimiter.key(rule, keySuffix);
        slots.compute(key, (k, v) -> {
            int next = (v == null ? 0 : v) - 1;
            return next <= 0 ? null : next;
        });
    }

    /** 当前占用的名额数（测试断言用）。 */
    public int slotCount(RateLimitRule rule, String keySuffix) {
        return slots.getOrDefault(RedisRateLimiter.key(rule, keySuffix), 0);
    }

    private TokenBucketState bucketOf(RateLimitRule rule, String keySuffix) {
        return buckets.computeIfAbsent(
                RedisRateLimiter.key(rule, keySuffix), k -> new TokenBucketState(rule.capacity(), nowMillis));
    }
}
