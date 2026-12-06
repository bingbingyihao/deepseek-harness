package com.deepseek.harness.business.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 会话存储的语义测试（基于内存实现）。
 *
 * <p>要钉住的核心契约是<b>三态区分</b>：
 *
 * <ul>
 *   <li>会话存在 → 返回值；</li>
 *   <li>会话<b>确认</b>不存在 → {@code null}（上层转 401）；</li>
 *   <li>存储不可用 → <b>抛异常</b>（上层转 503）。</li>
 * </ul>
 *
 * <p>第三点尤其重要：如果实现把「查不到」和「查不动」都返回 {@code null}，
 * Redis 抖动几秒就会让所有在线用户被清掉登录态、跳回登录页——而他们的令牌其实有效。
 */
class SessionStoreTest {

    private InMemorySessionStore store;

    @BeforeEach
    void setUp() {
        store = new InMemorySessionStore();
    }

    @Test
    void 创建后可查到() {
        store.create("sid-1", 7L, "alice", 0, 3_600_000L);
        SessionRecord found = store.find("sid-1");
        assertNotNull(found);
        assertEquals(7L, found.userId());
        assertEquals("alice", found.username());
        assertEquals(0, found.tokenVersion());
    }

    /** 查不到必须是 {@code null}（「确认不存在」），不是异常。 */
    @Test
    void 不存在的会话返回null() {
        assertNull(store.find("never-created"));
        assertNull(store.find(""));
        assertNull(store.find(null));
    }

    /** 存储不可用时必须抛异常，<b>不能</b>返回 null。 */
    @Test
    void 存储不可用时抛异常而不是返回null() {
        store.setDown(true);
        assertThrows(SessionStore.SessionStoreUnavailableException.class, () -> store.find("sid-1"));
    }

    @Test
    void 登出后查不到() {
        store.create("sid-1", 7L, "alice", 0, 3_600_000L);
        store.revoke("sid-1");
        assertNull(store.find("sid-1"));
        assertEquals(0, store.size());
    }

    /** 登出必须同时清索引，否则「按用户强制下线」会漏掉已登出的会话。 */
    @Test
    void 登出同步清理用户索引() {
        store.create("sid-1", 7L, "alice", 0, 3_600_000L);
        assertEquals(1, store.listOfUser(7L).size());
        store.revoke("sid-1");
        assertTrue(store.listOfUser(7L).isEmpty(), "索引应同步移除");
        assertTrue(store.indexSnapshot().isEmpty(), "索引空了应整体移除，不留空 Set");
    }

    /** 一个用户可有多条会话（多设备登录），强制下线要全部清掉。 */
    @Test
    void 强制下线清掉该用户全部会话() {
        store.create("sid-a", 7L, "alice", 0, 3_600_000L);
        store.create("sid-b", 7L, "alice", 0, 3_600_000L);
        store.create("sid-c", 8L, "bob", 0, 3_600_000L);

        int revoked = store.revokeAllOfUser(7L);

        assertEquals(2, revoked, "应吊销 alice 的 2 条会话");
        assertNull(store.find("sid-a"));
        assertNull(store.find("sid-b"));
        assertNotNull(store.find("sid-c"), "bob 的会话不该受影响");
        assertTrue(store.listOfUser(7L).isEmpty());
    }

    /** 吊销不存在的用户：返回 0，不抛异常（幂等）。 */
    @Test
    void 吊销无会话用户返回0() {
        assertEquals(0, store.revokeAllOfUser(999L));
        assertEquals(0, store.revokeAllOfUser(null));
    }

    /** 续期只更新 lastSeenAt，不改其它字段。 */
    @Test
    void 续期刷新最近使用时间() throws Exception {
        SessionRecord created = store.create("sid-1", 7L, "alice", 3, 3_600_000L);
        Thread.sleep(5);
        store.touch("sid-1", 3_600_000L, 0.33);
        SessionRecord after = store.find("sid-1");
        assertTrue(after.lastSeenAt() >= created.lastSeenAt());
        assertEquals(3, after.tokenVersion(), "续期不该改动令牌版本");
        assertEquals("alice", after.username());
    }

    /** 续期一条不存在的会话：静默忽略（并发登出是正常现象）。 */
    @Test
    void 续期不存在的会话不抛异常() {
        store.touch("never-created", 3_600_000L, 0.33);
    }

    /** 存储不可用时，所有写操作都要抛异常（不能静默失败）。 */
    @Test
    void 存储不可用时写操作也抛异常() {
        store.setDown(true);
        assertThrows(
                SessionStore.SessionStoreUnavailableException.class, () -> store.create("sid-x", 1L, "u", 0, 1000L));
        assertThrows(SessionStore.SessionStoreUnavailableException.class, () -> store.revoke("sid-x"));
        assertThrows(SessionStore.SessionStoreUnavailableException.class, () -> store.revokeAllOfUser(1L));
    }
}
