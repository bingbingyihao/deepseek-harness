package com.deepseek.harness.business.rate;

/**
 * 限流器的抽象。
 *
 * <p><b>为什么定义接口而不是直接调 Redis</b>：单测需要脱离 Redis 跑
 * （CI 环境不一定有 Redis），而生产实现必须是 Redis（跨实例 + 重启不清零）。
 * 把两者隔开，测试就能注入一个内存实现验证上层逻辑（拦截器、登录守卫）。
 *
 * <p><b>实现方必须自己处理 Redis 故障</b>，不能把异常抛给调用方：
 * 降级策略是业务决策（登录 fail-closed、业务 fail-open），
 * 由实现按 {@link RateLimitRule#failClosed()} 决定，而不是让每个调用点各写一遍 try-catch。
 */
public interface RateLimiter {

    /**
     * 尝试消耗令牌。
     *
     * @param rule 规则
     * @param keySuffix key 后缀（IP / 用户名 / 用户 id），实现负责拼成完整 key
     * @param cost 消耗数量（通常为 1）
     * @return 判定结果（含剩余令牌与重试秒数）
     */
    Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost);

    /**
     * 只读查询：当前桶里还剩几枚，<b>不消耗、也不推进补充时间戳之外的状态</b>。
     *
     * <p>用途：登录前先问「这个 IP/账号是否已耗尽」，耗尽就直接 401/429，
     * 把 BCrypt 的 CPU 成本省下来。这一步不能扣令牌，否则被锁的人每次重试都在续期。
     */
    int peek(RateLimitRule rule, String keySuffix);

    /** 把桶重置为满（登录成功后清掉失败计数）。 */
    void reset(RateLimitRule rule, String keySuffix);

    /**
     * 并发类计数：占一个名额（相当于 tryAcquire 但语义是「正在进行的数量」）。
     *
     * @return 成功时 {@code true}；已达上限 {@code false}
     */
    boolean acquireSlot(RateLimitRule rule, String keySuffix);

    /** 释放一个名额（任务结束 / SSE 连接关闭时调用，必须写在 finally 或关闭回调里）。 */
    void releaseSlot(RateLimitRule rule, String keySuffix);

    /** 一次限流判定结果。 */
    record Decision(boolean allowed, int remaining, int retryAfterSeconds) {

        public static Decision allow(int remaining) {
            return new Decision(true, remaining, 0);
        }

        public static Decision deny(int remaining, int retryAfterSeconds) {
            return new Decision(false, remaining, Math.max(1, retryAfterSeconds));
        }
    }
}
