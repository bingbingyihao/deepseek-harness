package com.deepseek.harness.business.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 会话存储的集成测试：验证 Lua 脚本、TTL 与索引一致性。
 *
 * <p><b>为什么需要这一层</b>：{@code SessionStoreTest} 只验证业务语义，
 * 而真正的风险在「脚本/命令写错」——例如续期脚本没判 EXISTS 就把已删除的会话
 * 又写回来（会出现「登出后仍然有效」这种致命问题），或索引与会话不同步。
 *
 * <p>连不上 Redis 时整个类跳过（见 {@code assumeTrue}），不让 CI 因缺 Redis 而红。
 */
class RedisSessionStoreIT {

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RedisSessionStore store;

    private boolean redisAvailable;

    @BeforeEach
    void setUp() {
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
        redis = new StringRedisTemplate(factory);
        store = new RedisSessionStore(redis);
    }

    @AfterEach
    void tearDown() {
        if (factory != null && redisAvailable) {
            // 清理本次测试可能留下的 key，避免污染本机 Redis
            var keys = redis.keys("sess:*");
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
            }
        }
        if (factory != null) {
            factory.destroy();
        }
    }

    private String uniqueSid() {
        return "it-" + java.util.UUID.randomUUID();
    }

    @Test
    void 创建后可查到且字段完整() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        store.create(sid, 42L, "alice", 3, 60_000L);

        SessionRecord found = store.find(sid);
        assertNotNull(found);
        assertEquals(42L, found.userId());
        assertEquals("alice", found.username());
        assertEquals(3, found.tokenVersion());
        assertTrue(found.createdAt() > 0);
    }

    /** 会话 key 必须有 TTL，否则登出后残留的会话永不消失。 */
    @Test
    void 会话带TTL() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        store.create(sid, 42L, "alice", 0, 60_000L);
        Long ttl = redis.getExpire(RedisSessionStore.SESSION_PREFIX + sid, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue(ttl != null && ttl > 0, "会话必须有 TTL，实际=" + ttl);
    }

    @Test
    void 登出后查不到且索引清理() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        store.create(sid, 43L, "bob", 0, 60_000L);
        assertEquals(List.of(sid), store.listOfUser(43L));

        store.revoke(sid);

        assertNull(store.find(sid));
        assertTrue(store.listOfUser(43L).isEmpty(), "索引应同步清理");
    }

    @Test
    void 强制下线清掉该用户全部会话() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String s1 = uniqueSid();
        String s2 = uniqueSid();
        store.create(s1, 44L, "carol", 0, 60_000L);
        store.create(s2, 44L, "carol", 0, 60_000L);

        int revoked = store.revokeAllOfUser(44L);

        assertEquals(2, revoked);
        assertNull(store.find(s1));
        assertNull(store.find(s2));
        assertTrue(store.listOfUser(44L).isEmpty());
    }

    /**
     * 续期不能「复活」已删除的会话。
     *
     * <p>这是最危险的场景：若脚本没判 EXISTS，先 HSET 再判 TTL，
     * 已登出的会话会被重新写回 Redis——表现为「登出后仍然有效」。
     */
    @Test
    void 续期不会复活已登出的会话() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        store.create(sid, 45L, "dave", 0, 60_000L);
        store.revoke(sid);

        store.touch(sid, 60_000L, 0.33);

        assertNull(store.find(sid), "续期不该把已删除的会话写回来");
    }

    /** 续期会把快过期的会话延长到满值。 */
    @Test
    void 续期延长快过期的会话() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        // 先给一个很短的 TTL，让它处于「该续期」的区间
        store.create(sid, 46L, "erin", 0, 3_000L);
        Thread.sleep(200);

        store.touch(sid, 60_000L, 0.33);

        Long ttl = redis.getExpire(RedisSessionStore.SESSION_PREFIX + sid, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue(ttl != null && ttl > 3_000L, "续期后 TTL 应变长，实际=" + ttl);
    }

    /** 剩余 TTL 还很充裕时不该续期（避免每个请求都写 Redis）。 */
    @Test
    void 剩余充足时不续期() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        String sid = uniqueSid();
        store.create(sid, 47L, "frank", 0, 600_000L);
        Long before =
                redis.getExpire(RedisSessionStore.SESSION_PREFIX + sid, java.util.concurrent.TimeUnit.MILLISECONDS);

        store.touch(sid, 600_000L, 0.33);

        Long after =
                redis.getExpire(RedisSessionStore.SESSION_PREFIX + sid, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertNotNull(before);
        assertNotNull(after);
        // 允许少量误差（执行耗时），但不应出现「续到满值」那种跳变
        assertTrue(after <= before + 100, "充足时不该续期：before=" + before + " after=" + after);
    }

    /** Redis 不可用时 find 必须抛异常（上层转 503），不能返回 null（会被当成 401）。 */
    @Test
    void Redis不可用时find抛异常() {
        org.junit.jupiter.api.Assumptions.assumeTrue(redisAvailable, "本机没有 Redis，跳过");
        // 指向一个不存在的端口来模拟不可用
        RedisStandaloneConfiguration bad = new RedisStandaloneConfiguration("127.0.0.1", 6399);
        LettuceConnectionFactory badFactory = new LettuceConnectionFactory(bad);
        badFactory.afterPropertiesSet();
        badFactory.start();
        try {
            RedisSessionStore broken = new RedisSessionStore(new StringRedisTemplate(badFactory));
            assertThrows(SessionStore.SessionStoreUnavailableException.class, () -> broken.find("any-sid"));
        } finally {
            badFactory.destroy();
        }
    }
}
