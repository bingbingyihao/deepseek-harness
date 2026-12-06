package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 令牌桶的<b>集成</b>测试：验证 Lua 脚本与真实 Redis 的交互。
 *
 * <p><b>为什么必须有这一层</b>：{@code TokenBucketStateTest} 只验证了数学，
 * 而真正的风险在「脚本写错」——比如漏了 {@code tostring}、把 {@code HMGET} 顺序搞反、
 * 忘了 {@code PEXPIRE}。这些错误单测发现不了，一上线就是「限流看起来生效但数量不对」。
 *
 * <p><b>连不上 Redis 时整个类会被跳过</b>（见 {@code assumeTrue}），
 * 而不是失败：CI 环境不保证有 Redis，让它红一片没有意义。
 * 本地有 Redis 时会真正跑起来。
 */
class RedisRateLimiterIT {

    private LettuceConnectionFactory factory;

    private RedisRateLimiter limiter;

    private HarnessProperties props;

    private boolean redisAvailable;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        String host = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        try (var connection = factory.getConnection()) {
            connection.ping();
            redisAvailable = true;
        } catch (Exception e) {
            redisAvailable = false;
        }
        limiter = new RedisRateLimiter(new StringRedisTemplate(factory), props);
    }

    @AfterEach
    void tearDown() {
        if (factory != null) {
            factory.destroy();
        }
    }

    /** 每个用例用独立的 key 后缀，避免互相干扰。 */
    private String uniqueKey(String prefix) {
        return prefix + "-" + java.util.UUID.randomUUID();
    }

    @Test
    void 脚本按容量放行并拒绝超额() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:basic", 5, 60, false);
        String key = uniqueKey("u1");
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire(rule, key, 1).allowed(), "第 " + (i + 1) + " 次应放行");
        }
        RateLimiter.Decision denied = limiter.tryAcquire(rule, key, 1);
        assertFalse(denied.allowed(), "第 6 次应拒绝");
        assertEquals(0, denied.remaining());
        assertTrue(denied.retryAfterSeconds() >= 1, "拒绝时必须给出重试秒数");
    }

    /** peek 不应消耗令牌（登录守卫用它判断是否锁定）。 */
    @Test
    void peek不消耗令牌() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:peek", 3, 60, false);
        String key = uniqueKey("u2");
        assertEquals(3, limiter.peek(rule, key), "未使用的桶应是满的");
        assertEquals(3, limiter.peek(rule, key), "重复 peek 不应减少");
        assertTrue(limiter.tryAcquire(rule, key, 1).allowed());
        assertEquals(2, limiter.peek(rule, key), "扣一枚后剩 2");
    }

    /** reset 清空计数（登录成功后调用）。 */
    @Test
    void reset清空计数() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:reset", 2, 60, false);
        String key = uniqueKey("u3");
        limiter.tryAcquire(rule, key, 1);
        limiter.tryAcquire(rule, key, 1);
        assertFalse(limiter.tryAcquire(rule, key, 1).allowed());
        limiter.reset(rule, key);
        assertTrue(limiter.tryAcquire(rule, key, 1).allowed(), "reset 后应恢复满桶");
    }

    /** key 必须有 TTL，否则长期堆积。 */
    @Test
    void key带TTL() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:ttl", 5, 60, false);
        String key = uniqueKey("u4");
        limiter.tryAcquire(rule, key, 1);
        Long ttl = factory.getConnection().keyCommands().ttl((RedisRateLimiter.key(rule, key)).getBytes());
        assertTrue(ttl != null && ttl > 0, "限流 key 必须有 TTL，实际=" + ttl);
    }

    /** 名额计数：占满后拒绝，释放后可再占。 */
    @Test
    void 名额占用与释放() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:slot", 3, 60, false);
        String key = uniqueKey("u5");
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.acquireSlot(rule, key), "第 " + (i + 1) + " 个名额应拿到");
        }
        assertFalse(limiter.acquireSlot(rule, key), "第 4 个应被拒");
        limiter.releaseSlot(rule, key);
        assertTrue(limiter.acquireSlot(rule, key), "释放后应能再占");
    }

    /** 重复释放不应把计数减成负数（否则用户获得超额名额）。 */
    @Test
    void 重复释放不成负数() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:dup", 2, 60, false);
        String key = uniqueKey("u6");
        limiter.acquireSlot(rule, key);
        limiter.releaseSlot(rule, key);
        limiter.releaseSlot(rule, key);
        limiter.releaseSlot(rule, key);
        // 计数归零后应能拿满 2 个名额（而不是因为 -2 而超额）
        assertTrue(limiter.acquireSlot(rule, key));
        assertTrue(limiter.acquireSlot(rule, key));
        assertFalse(limiter.acquireSlot(rule, key), "最多仍只有 2 个名额");
    }

    /**
     * 并发下不超额——这是「用 Lua 保证原子」的核心验证。
     *
     * <p>若脚本不是原子的，多个请求会各自读到「还有名额」而各放行一次，
     * 实际通过数会超过容量。这也是「并发压测发现限流不生效」的典型成因。
     */
    @Test
    void 并发下不超额() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过集成测试");
        RateLimitRule rule = new RateLimitRule("it:concurrent", 10, 60, false);
        String key = uniqueKey("u7");
        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowedCount = new AtomicInteger();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (limiter.tryAcquire(rule, key, 1).allowed()) {
                    allowedCount.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (var f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();
        assertEquals(10, allowedCount.get(), "50 个并发请求中应恰好放行 10 个（容量）");
    }
}
