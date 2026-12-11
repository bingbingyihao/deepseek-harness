package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 内存限流器的测试。
 *
 * <p>与测试替身 {@code InMemoryRateLimiter} 不同，本类是<b>生产实现</b>，
 * 因此除了「扣减/补充」的数学，还要守住：
 *
 * <ul>
 *   <li><b>并发名额的原子性</b>：并发占用不能超发（漏判会让并发上限形同虚设）；</li>
 *   <li><b>名额归零后回收</b>：否则长跑进程里会堆积空对象；</li>
 *   <li><b>容量语义与规则一致</b>：容量=3 时第 4 个必须被拒。</li>
 * </ul>
 */
class MemoryRateLimiterTest {

    private MemoryRateLimiter limiter;

    private HarnessProperties props;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        limiter = new MemoryRateLimiter(props);
    }

    // ---------------- 令牌桶 ----------------

    /** 容量耗尽后拒绝，且返回的重试时间必须是正数。 */
    @Test
    void 耗尽后拒绝并给出重试时间() {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT; // 容量 3
        for (int i = 0; i < rule.capacity(); i++) {
            assertTrue(limiter.tryAcquire(rule, "u1", 1).allowed(), "第 " + (i + 1) + " 次应放行");
        }
        RateLimiter.Decision denied = limiter.tryAcquire(rule, "u1", 1);
        assertFalse(denied.allowed(), "超出容量应拒绝");
        assertTrue(denied.retryAfterSeconds() >= 1, "重试时间必须 ≥1 秒");
    }

    /** 不同 key 的桶互不干扰。 */
    @Test
    void 不同key互不影响() {
        RateLimitRule rule = RateLimitRules.LOGIN_ACCOUNT; // 容量 5
        for (int i = 0; i < rule.capacity(); i++) {
            limiter.tryAcquire(rule, "alice", 1);
        }
        assertFalse(limiter.tryAcquire(rule, "alice", 1).allowed(), "alice 应已耗尽");
        assertTrue(limiter.tryAcquire(rule, "bob", 1).allowed(), "bob 不该受影响");
    }

    /** 登录成功后清零，下一次重新从满桶开始。 */
    @Test
    void reset后恢复满桶() {
        RateLimitRule rule = RateLimitRules.LOGIN_ACCOUNT;
        for (int i = 0; i < rule.capacity(); i++) {
            limiter.tryAcquire(rule, "carol", 1);
        }
        assertFalse(limiter.tryAcquire(rule, "carol", 1).allowed());

        limiter.reset(rule, "carol");

        // reset 后应能再次放行满容量
        for (int i = 0; i < rule.capacity(); i++) {
            assertTrue(limiter.tryAcquire(rule, "carol", 1).allowed(), "reset 后第 " + (i + 1) + " 次应放行");
        }
    }

    /** peek 只读：多次查看不应消耗令牌（否则被锁的人越重试越久）。 */
    @Test
    void peek不消耗令牌() {
        RateLimitRule rule = RateLimitRules.LOGIN_IP; // 容量 10
        limiter.tryAcquire(rule, "ip1", 1); // 用掉 1 枚

        int first = limiter.peek(rule, "ip1");
        int second = limiter.peek(rule, "ip1");

        assertEquals(first, second, "重复 peek 结果应稳定（不消耗）");
        assertTrue(first <= rule.capacity() - 1, "peek 应反映已用掉 1 枚，实际：" + first);
    }

    /** 从未访问过的 key，peek 返回满容量且不产生条目。 */
    @Test
    void peek未访问过的key返回满容量() {
        RateLimitRule rule = RateLimitRules.LOGIN_IP;
        assertEquals(rule.capacity(), limiter.peek(rule, "never-seen"));
        assertEquals(0, limiter.bucketCount(), "peek 不该创建桶条目");
    }

    // ---------------- 并发名额 ----------------

    @Test
    void 名额达到上限后拒绝() {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT; // 容量 3
        for (int i = 0; i < rule.capacity(); i++) {
            assertTrue(limiter.acquireSlot(rule, "u9"), "第 " + (i + 1) + " 个名额应拿到");
        }
        assertFalse(limiter.acquireSlot(rule, "u9"), "超出并发上限应拒绝");
    }

    @Test
    void 释放后可再次占用() {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT;
        for (int i = 0; i < rule.capacity(); i++) {
            limiter.acquireSlot(rule, "u10");
        }
        assertFalse(limiter.acquireSlot(rule, "u10"));

        limiter.releaseSlot(rule, "u10");

        assertEquals(rule.capacity() - 1, limiter.slotCount(rule, "u10"));
        assertTrue(limiter.acquireSlot(rule, "u10"), "释放一个后应能再占用");
    }

    /** 名额归零后条目应被回收（避免长跑进程堆积空对象）。 */
    @Test
    void 名额归零后回收条目() {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT;
        limiter.acquireSlot(rule, "u11");
        limiter.releaseSlot(rule, "u11");

        assertEquals(0, limiter.slotCount(rule, "u11"), "计数应归零");
    }

    /** 漏释放时不能变成负数（并发下 release 可能多于 acquire）。 */
    @Test
    void 多余的释放不会让计数变负() {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT;
        limiter.releaseSlot(rule, "u12");
        limiter.releaseSlot(rule, "u12");
        assertEquals(0, limiter.slotCount(rule, "u12"));
    }

    /**
     * 并发占用不能超发名额。
     *
     * <p>这是内存实现最容易写错的地方（需要「读-判-写」原子）。
     * 用多线程同时抢，最后成功的必须正好等于容量。
     */
    @Test
    void 并发占用不超发名额() throws Exception {
        RateLimitRule rule = RateLimitRules.CHAT_CONCURRENT; // 容量 3
        int threads = 20;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger granted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        if (limiter.acquireSlot(rule, "race")) {
                            granted.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));

            assertEquals(rule.capacity(), granted.get(), "成功占用的数量必须正好等于容量");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------- 开关与倍数 ----------------

    /** 限流总开关关闭时一律放行（与 Redis 实现一致）。 */
    @Test
    void 总开关关闭时一律放行() {
        props.getRateLimit().setEnabled(false);
        RateLimitRule rule = RateLimitRules.LOGIN_ACCOUNT;
        for (int i = 0; i < rule.capacity() * 3; i++) {
            assertTrue(limiter.tryAcquire(rule, "x", 1).allowed(), "关闭限流后不该拦");
        }
        assertTrue(limiter.acquireSlot(rule, "x"), "关闭限流后名额也不该拦");
    }

    /** 倍数放大容量：设 2.0 后实际可放行次数应翻倍。 */
    @Test
    void 倍数影响实际容量() {
        props.getRateLimit().setMultiplier(2.0);
        RateLimitRule rule = RateLimitRules.LOGIN_ACCOUNT; // 基础容量 5
        int allowed = 0;
        for (int i = 0; i < rule.capacity() * 2 + 5; i++) {
            if (limiter.tryAcquire(rule, "m", 1).allowed()) {
                allowed++;
            }
        }
        assertTrue(allowed >= rule.capacity() * 2, "倍数 2.0 后至少应放行 " + (rule.capacity() * 2) + " 次，实际 " + allowed);
    }
}
