package com.deepseek.harness.business.rate;

/**
 * 一条限流规则的不可变定义。
 *
 * <p><b>为什么限额写在代码里而不是 yml</b>：容量与补充速率不是「随手可调的数字」，
 * 它们与业务语义强绑定——比如「登录按<b>失败次数</b>扣、成功要清零」这件事
 * 根本无法用 yml 表达。把语义留在代码里、只把「总开关」与「全局倍数」放进配置，
 * 才不会让人误以为改个数字就能改行为。
 *
 * <p>容量与速率的含义（令牌桶）：
 * <ul>
 *   <li>{@code capacity}：桶里最多攒几枚。等于「允许的突发上限」；
 *   <li>{@code windowSeconds}：把空桶补满需要多少秒。等于「持续速率的倒数 × capacity」。
 * </ul>
 *
 * <p>例：{@code capacity=10, windowSeconds=900} 表示「15 分钟补满 10 枚」，
 * 即平均 90 秒 1 枚，但允许一次突发掉 10 枚。
 *
 * @param id 规则标识，同时作为 Redis key 前缀（须唯一，见 {@code RateLimitRulesTest}）
 * @param capacity 桶容量（&gt;0）
 * @param windowSeconds 空桶补满所需秒数（&gt;0）
 * @param failClosed Redis 不可用时是否拒绝（登录类为 true，业务类为 false）
 */
public record RateLimitRule(String id, int capacity, int windowSeconds, boolean failClosed) {

    public RateLimitRule {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("限流规则 id 不能为空");
        }
        if (capacity <= 0) {
            throw new IllegalArgumentException("限流规则容量必须为正数: " + id);
        }
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("限流规则窗口必须为正数: " + id);
        }
    }

    /** 每毫秒补充多少枚令牌（供 Lua 脚本使用）。 */
    public double refillPerMillis() {
        return (double) capacity / (windowSeconds * 1000.0);
    }

    /**
     * key 的兜底 TTL（毫秒）。
     *
     * <p>取「回满耗时 × 2」：保证桶自然回满之后 key 还能再活一段，
     * 不会出现「刚补满就被删、下次又拿到一个满桶」的突变。
     * 同时保证长期不用的 key 最终会被回收，不会永久堆积。
     */
    public long ttlMillis() {
        return (long) windowSeconds * 1000L * 2L;
    }

    /** 按全局倍数派生出实际生效的规则（倍数无效时按 1.0）。 */
    public RateLimitRule scaled(double multiplier) {
        double m = multiplier > 0 ? multiplier : 1.0;
        if (m == 1.0) {
            return this;
        }
        // 容量至少 1：倍数小于 1 时不能把容量压到 0，否则任何请求都会被拒
        int scaledCapacity = Math.max(1, (int) Math.round(capacity * m));
        int scaledWindow = Math.max(1, (int) Math.round(windowSeconds * m));
        return new RateLimitRule(id, scaledCapacity, scaledWindow, failClosed);
    }

    /**
     * 慢速路径：从「当前剩余令牌」到「够扣一次」还要等多少秒。
     *
     * <p>用于填 {@code Retry-After} 响应头。向上取整，且至少 1 秒——
     * 返回 0 会让客户端立刻重试，等于没拦。
     */
    public int retryAfterSeconds(int remaining) {
        if (remaining >= capacity) {
            return 1;
        }
        double tokensNeeded = capacity - remaining;
        double millis = tokensNeeded / refillPerMillis();
        return Math.max(1, (int) Math.ceil(millis / 1000.0));
    }
}
