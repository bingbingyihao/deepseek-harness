package com.deepseek.harness.business.rate;

/**
 * 令牌桶的<b>纯函数</b>核心：不碰 Redis、不碰时间，只做数学。
 *
 * <p><b>为什么把数学单独抽出来</b>：令牌桶的 bug 几乎都是「差一」或「毫秒算错」，
 * 这类问题在黑盒测试里表现为偶发（要凑特定时序才复现）。放到纯函数里，
 * 就能用固定输入稳定断言。Redis 侧的 Lua 脚本必须与这里的逻辑逐行对应，
 * 两者一致性由 {@code TokenBucketStateTest} 与集成测试共同保证。
 *
 * <p>状态只有两个字段，因此桶的内存占用是固定的——这正是选它而不是
 * 「滑动窗口存每次时间戳」的理由。
 */
public final class TokenBucketState {

    /** 当前可用令牌数（可以是小数，允许精确到亚毫秒的补充）。 */
    private double tokens;

    /** 上次补充令牌的时间戳（毫秒）。 */
    private long timestampMillis;

    /**
     * 新建一个满桶。
     *
     * @param capacity 容量
     * @param nowMillis 当前时间戳
     */
    public TokenBucketState(int capacity, long nowMillis) {
        this.tokens = capacity;
        this.timestampMillis = nowMillis;
    }

    /** 用于从存储中恢复时的构造。 */
    public TokenBucketState(double tokens, long timestampMillis) {
        this.tokens = tokens;
        this.timestampMillis = timestampMillis;
    }

    /**
     * 按经过的时间补充令牌，然后尝试扣减。
     *
     * <p>顺序不可换：<b>先补充再扣减</b>。反过来的话，一个已经空了的桶
     * 无论等多久都永远扣不动（因为扣减时 tokens=0 直接失败，且这次失败不会推进 ts）。
     *
     * @param rule 规则（提供容量与补充速率）
     * @param cost 本次消耗
     * @param nowMillis 当前时间戳
     * @return 是否放行
     */
    public boolean tryAcquire(RateLimitRule rule, int cost, long nowMillis) {
        refill(rule, nowMillis);
        if (tokens + 1e-9 < cost) {
            return false;
        }
        tokens -= cost;
        return true;
    }

    /**
     * 仅补充令牌，不扣减。
     *
     * <p>用途：<b>登录接口的「先查是否已锁定」</b>。
     * 那一步只想知道「现在还剩几枚」，不能把「被拒的请求」也计入消耗，
     * 否则一个被锁定的 IP 每次重试都在刷新 ts，桶永远补不满——锁定会变成无限期。
     */
    public void refill(RateLimitRule rule, long nowMillis) {
        long elapsed = nowMillis - timestampMillis;
        if (elapsed <= 0) {
            // 时间没前进（或时钟回拨）：不补充，但也不把 ts 往回写，避免时钟漂移被利用
            return;
        }
        double replenished = elapsed * rule.refillPerMillis();
        if (replenished > 0) {
            tokens = Math.min(rule.capacity(), tokens + replenished);
        }
        timestampMillis = nowMillis;
    }

    /** 重置为满桶（登录成功后清零该账号的失败计数）。 */
    public void reset(int capacity, long nowMillis) {
        this.tokens = capacity;
        this.timestampMillis = nowMillis;
    }

    /** 当前可用令牌数（向下取整，供响应头展示与 Retry-After 计算）。 */
    public int remaining() {
        return (int) Math.floor(tokens + 1e-9);
    }

    public long timestampMillis() {
        return timestampMillis;
    }

    /** 供 Redis 侧序列化用（保留小数，否则频繁读写的桶会因取整而"丢令牌"）。 */
    public double rawTokens() {
        return tokens;
    }
}
