package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 令牌桶的<b>数学</b>验证（纯函数，不碰 Redis）。
 *
 * <p><b>为什么单独测数学</b>：令牌桶的 bug 几乎都是「差一」或「毫秒换秒算错」，
 * 这类问题在集成测试里表现为偶发（要凑特定时序才复现），非常难定位。
 * 放到纯函数里就能用固定输入稳定断言。
 *
 * <p>Redis 侧的 Lua 脚本必须与这里逐行对应，两者一致性由
 * {@code RedisRateLimiterIT}（需真实 Redis，默认跳过）保证。
 */
class TokenBucketStateTest {

    /** 容量 10、15 分钟补满：即每 90 秒补 1 枚。 */
    private static final RateLimitRule RULE = new RateLimitRule("test:rule", 10, 900, false);

    private static final long T0 = 1_700_000_000_000L;

    @Test
    void 新建的桶是满的() {
        TokenBucketState bucket = new TokenBucketState(RULE.capacity(), T0);
        assertEquals(10, bucket.remaining());
    }

    @Test
    void 连续扣减到空后拒绝() {
        TokenBucketState bucket = new TokenBucketState(RULE.capacity(), T0);
        for (int i = 0; i < 10; i++) {
            assertTrue(bucket.tryAcquire(RULE, 1, T0), "第 " + (i + 1) + " 次应放行");
        }
        assertFalse(bucket.tryAcquire(RULE, 1, T0), "第 11 次应拒绝");
        assertEquals(0, bucket.remaining());
    }

    /** 空桶等 90 秒应恰好补回 1 枚——这是「持续速率」的核心断言。 */
    @Test
    void 空桶按速率补回一枚() {
        TokenBucketState bucket = new TokenBucketState(0, T0);
        assertFalse(bucket.tryAcquire(RULE, 1, T0), "空桶立刻请求应拒绝");
        // 89.9 秒：还差一点点
        assertFalse(bucket.tryAcquire(RULE, 1, T0 + 89_900), "89.9 秒时仍应拒绝");
        // 90 秒：恰好 1 枚
        assertTrue(bucket.tryAcquire(RULE, 1, T0 + 90_000), "90 秒后应放行");
    }

    /** 补充不能超过容量：空桶等一年也只能拿到满桶，不会攒成 100 枚。 */
    @Test
    void 补充不超过容量() {
        TokenBucketState bucket = new TokenBucketState(0, T0);
        bucket.refill(RULE, T0 + 365L * 24 * 3600 * 1000);
        assertEquals(10, bucket.remaining(), "补充应封顶在容量");
    }

    /**
     * 先补充再扣减的顺序验证。
     *
     * <p>若实现写成「先扣再补」（或忘了补），空桶无论如何都扣不动，
     * 这条断言会立刻失败——这是最容易写错的一处。
     */
    @Test
    void 空桶在长时间后仍能恢复使用() {
        TokenBucketState bucket = new TokenBucketState(0, T0);
        // 一整个窗口之后：满桶
        assertTrue(bucket.tryAcquire(RULE, 1, T0 + 900_000));
        assertEquals(9, bucket.remaining());
    }

    /** 时钟回拨或时间未前进时不应凭空补令牌（也不应把 ts 往回写）。 */
    @Test
    void 时间未前进时不补令牌() {
        TokenBucketState bucket = new TokenBucketState(0, T0);
        assertFalse(bucket.tryAcquire(RULE, 1, T0), "立即请求应拒绝");
        assertEquals(T0, bucket.timestampMillis(), "ts 不应被改回更早的时间");
        assertFalse(bucket.tryAcquire(RULE, 1, T0 - 10_000), "时钟回拨不应补充令牌");
    }

    /** reset 把桶恢复成满（登录成功后清零失败计数）。 */
    @Test
    void reset恢复满桶() {
        TokenBucketState bucket = new TokenBucketState(RULE.capacity(), T0);
        for (int i = 0; i < 10; i++) {
            bucket.tryAcquire(RULE, 1, T0);
        }
        assertEquals(0, bucket.remaining());
        bucket.reset(RULE.capacity(), T0 + 1000);
        assertEquals(10, bucket.remaining());
    }

    /**
     * peek 语义：{@link TokenBucketState#refill} 只补不扣。
     *
     * <p>登录守卫用它判断「是否已锁定」时不能扣令牌，
     * 否则被锁的人每次重试都在刷新 ts，桶永远补不满，锁定变成无限期。
     */
    @Test
    void 只补充不扣减() {
        TokenBucketState bucket = new TokenBucketState(0, T0);
        bucket.refill(RULE, T0 + 90_000);
        assertEquals(1, bucket.remaining(), "refill 应补上 1 枚");
        bucket.refill(RULE, T0 + 90_000);
        assertEquals(1, bucket.remaining(), "重复 refill 不应扣减也不应重复补");
    }
}
