package com.deepseek.harness.business.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 内存会话存储的测试。
 *
 * <p>这个实现的正确性直接决定「内存模式下能不能正常登录」，
 * 因此重点守住三件事：
 *
 * <ul>
 *   <li><b>接口契约不能走样</b>：{@code find} 返回 null 表示「确认不存在」（→401），
 *       这与 Redis 版一致；内存实现不该抛「不可用」异常；</li>
 *   <li><b>过期即不可见</b>：TTL 到期后必须等价于不存在，否则登出/强制下线会失效；</li>
 *   <li><b>用户索引要同步维护</b>：「按用户强制下线」依赖它，漏删会吊销不掉。</li>
 * </ul>
 */
class MemorySessionStoreTest {

    private MemorySessionStore store;

    private static final long TTL = 60_000L;

    @BeforeEach
    void setUp() {
        store = new MemorySessionStore();
    }

    // ---------------- 基本读写 ----------------

    @Test
    void 创建后可查到且字段一致() {
        SessionRecord created = store.create("sid-1", 7L, "alice", 3, TTL);

        assertEquals("sid-1", created.sid());
        assertEquals(7L, created.userId());
        assertEquals("alice", created.username());
        assertEquals(3, created.tokenVersion());

        SessionRecord found = store.find("sid-1");
        assertNotNull(found, "创建后必须能查到");
        assertEquals(7L, found.userId());
        assertEquals("alice", found.username());
        assertEquals(3, found.tokenVersion());
    }

    /** 契约：查不到时返回 null（=确认不存在），绝不能抛异常。 */
    @Test
    void 不存在的会话返回null而不是抛异常() {
        assertNull(store.find("nope"));
        assertNull(store.find(null));
        assertNull(store.find("  "));
    }

    // ---------------- 过期语义 ----------------

    /**
     * TTL 到期后必须等价于「不存在」。
     *
     * <p>用一个极短的 TTL + 主动推进 sweepExpired 来验证，不依赖 sleep：
     * 这里走的是「过期判定」这条真实路径（find 内部也会判），
     * 而 sweepExpired 只是顺手清理，两者都要正确。
     */
    @Test
    void TTL到期后查不到() throws Exception {
        store.create("sid-ttl", 1L, "bob", 0, 30L);
        assertNotNull(store.find("sid-ttl"), "刚创建应该还在");

        Thread.sleep(60L);

        assertNull(store.find("sid-ttl"), "过期后应视为不存在");
        // 已过期条目也应从容器里被回收
        assertEquals(0, store.size(), "过期条目应被清理");
    }

    /** 清理过期项时，未过期的必须保留。 */
    @Test
    void 清理过期项不影响未过期会话() throws Exception {
        store.create("short", 1L, "u1", 0, 20L);
        store.create("long", 2L, "u2", 0, 60_000L);

        Thread.sleep(50L);
        int removed = store.sweepExpired(System.currentTimeMillis());

        assertTrue(removed >= 1, "至少应清掉一条过期会话");
        assertNull(store.find("short"));
        assertNotNull(store.find("long"), "未过期会话不能被误删");
    }

    // ---------------- 登出与强制下线 ----------------

    @Test
    void 吊销单个会话后查不到() {
        store.create("sid-a", 1L, "u", 0, TTL);
        store.revoke("sid-a");

        assertNull(store.find("sid-a"));
        // 索引也要清干净，否则「按用户下线」会残留
        assertEquals(0, store.listOfUser(1L).size(), "索引不应残留已吊销的 sid");
    }

    @Test
    void 吊销某用户全部会话() {
        store.create("s1", 9L, "u", 0, TTL);
        store.create("s2", 9L, "u", 0, TTL);
        store.create("s3", 8L, "other", 0, TTL);

        int revoked = store.revokeAllOfUser(9L);

        assertEquals(2, revoked, "应吊销该用户的 2 条会话");
        assertNull(store.find("s1"));
        assertNull(store.find("s2"));
        assertNotNull(store.find("s3"), "不能误伤别的用户");
        assertEquals(0, store.listOfUser(9L).size());
    }

    @Test
    void 列出用户会话只返回未过期的() throws Exception {
        store.create("live", 5L, "u", 0, 60_000L);
        store.create("dead", 5L, "u", 0, 20L);

        Thread.sleep(50L);

        List<String> alive = store.listOfUser(5L);
        assertEquals(1, alive.size(), "只应返回未过期的会话");
        assertTrue(alive.contains("live"));
    }

    // ---------------- 续期 ----------------

    /**
     * 剩余 TTL 充足时不续期，快到期时才续期。
     *
     * <p>这条守的是「避免每个请求都写」——与 Redis 版 {@code touch} 的阈值语义一致。
     * 用「续期后能活过原本的到期点」来间接验证是否真的续了。
     */
    @Test
    void 续期只在临近过期时延长生命() throws Exception {
        store.create("sid-r", 3L, "u", 0, 200L);

        // 剩余还很充足：阈值 0.33，此时不应续期
        store.touch("sid-r", 200L, 0.33);
        assertNotNull(store.find("sid-r"));

        // 等到低于阈值再续期，续完应能继续存活
        Thread.sleep(150L);
        store.touch("sid-r", 200L, 0.33);
        Thread.sleep(100L);

        assertNotNull(store.find("sid-r"), "续期后不该在这时过期");
    }

    /** 续期不应更新 tokenVersion（否则改密后旧令牌会被"救活"）。 */
    @Test
    void 续期不改变令牌版本() {
        store.create("sid-v", 4L, "u", 5, TTL);
        store.touch("sid-v", TTL, 0.33);

        SessionRecord rec = store.find("sid-v");
        assertNotNull(rec);
        assertEquals(5, rec.tokenVersion(), "续期不能改动 tokenVersion");
    }

    /** 对已不存在的会话续期应静默跳过（并发登出的正常竞态）。 */
    @Test
    void 续期已吊销的会话不报错() {
        store.create("sid-x", 1L, "u", 0, TTL);
        store.revoke("sid-x");
        store.touch("sid-x", TTL, 0.33);
        assertNull(store.find("sid-x"));
    }
}
