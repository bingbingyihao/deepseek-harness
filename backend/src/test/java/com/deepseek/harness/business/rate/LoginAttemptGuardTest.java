package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 登录失败守卫的语义测试。
 *
 * <p>这是本项目「撞库防护」的全部逻辑，要钉住四条语义：
 *
 * <ol>
 *   <li>只有<b>失败</b>才计数——成功不消耗额度；</li>
 *   <li>成功要<b>清零</b>——否则用户忘口令试几次后改好密码仍被锁；</li>
 *   <li>账号维度<b>换 IP 也不解除</b>——这是防「换 IP 打同一账号」的关键；</li>
 *   <li>账号 key 必须<b>大小写不敏感</b>——否则改个大小写就绕过限额。</li>
 * </ol>
 */
class LoginAttemptGuardTest {

    private InMemoryRateLimiter limiter;

    private LoginAttemptGuard guard;

    private HarnessProperties props;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        limiter = new InMemoryRateLimiter(props);
        guard = new LoginAttemptGuard(limiter, new ClientIpResolver(props), props);
    }

    private MockHttpServletRequest requestFrom(String ip) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        req.setRemoteAddr(ip);
        return req;
    }

    @Test
    void 初始状态未锁定() {
        assertFalse(guard.checkLocked(requestFrom("1.1.1.1"), "alice").locked());
    }

    /** 连续失败到账号限额（5 次）后应锁定。 */
    @Test
    void 失败达到账号限额后锁定() {
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < RateLimitRules.LOGIN_ACCOUNT.capacity(); i++) {
            assertFalse(guard.checkLocked(req, "alice").locked(), "第 " + (i + 1) + " 次失败前还不该锁");
            guard.recordFailure(req, "alice");
        }
        assertTrue(guard.checkLocked(req, "alice").locked(), "达到限额后应锁定");
    }

    /**
     * 账号锁不受 IP 影响：换个 IP 仍锁定。
     *
     * <p>这是防「换 IP 打同一账号」的核心断言。
     */
    @Test
    void 换IP不能解除账号锁定() {
        MockHttpServletRequest attacker = requestFrom("1.1.1.1");
        for (int i = 0; i < RateLimitRules.LOGIN_ACCOUNT.capacity(); i++) {
            guard.recordFailure(attacker, "alice");
        }
        // 换一个全新 IP 再查同一账号
        MockHttpServletRequest another = requestFrom("9.9.9.9");
        assertTrue(guard.checkLocked(another, "alice").locked(), "换 IP 后账号仍应锁定");
    }

    /** IP 锁定则所有账号都进不来（挡「同一 IP 撞库字典」）。 */
    @Test
    void IP达到限额后锁定() {
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < RateLimitRules.LOGIN_IP.capacity(); i++) {
            guard.recordFailure(req, "user" + i);
        }
        assertTrue(guard.checkLocked(req, "another-user").locked(), "IP 达限额后应锁定");
    }

    /** 成功登录清零：忘口令试 4 次后成功，不应再被锁。 */
    @Test
    void 成功后清空账号失败计数() {
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < 4; i++) {
            guard.recordFailure(req, "alice");
        }
        guard.clearFailures("alice");
        assertFalse(guard.checkLocked(req, "alice").locked(), "清零后不应锁定");
        // 清零后应重新有完整的 5 次额度
        assertEquals(RateLimitRules.LOGIN_ACCOUNT.capacity(), limiter.peek(RateLimitRules.LOGIN_ACCOUNT, "alice"));
    }

    /**
     * 账号 key 大小写不敏感。
     *
     * <p>库的排序规则不敏感，{@code Admin} 与 {@code admin} 是同一个账号；
     * 若 key 按原样拼，改大小写就能拿到新桶，把 5 次限额变成 2^5 次。
     */
    @Test
    void 账号大小写视为同一个桶() {
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < RateLimitRules.LOGIN_ACCOUNT.capacity(); i++) {
            guard.recordFailure(req, i % 2 == 0 ? "Alice" : "aLiCe");
        }
        assertTrue(guard.checkLocked(req, "ALICE").locked(), "大小写变体应共享同一个桶");
    }

    /** 前后空白也要归一化，否则 " alice" 是另一个桶。 */
    @Test
    void 账号前后空白被归一化() {
        assertEquals("alice", LoginAttemptGuard.normalizeAccount("  Alice  "));
        assertEquals(null, LoginAttemptGuard.normalizeAccount("   "));
        assertEquals(null, LoginAttemptGuard.normalizeAccount(null));
    }

    /** 总开关关闭时全部放行（排障用）。 */
    @Test
    void 关闭限流时放行() {
        props.getRateLimit().setEnabled(false);
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < 100; i++) {
            guard.recordFailure(req, "alice");
        }
        assertFalse(guard.checkLocked(req, "alice").locked(), "关闭限流后不应锁定");
    }

    /** 时间过去足够久之后应自动解锁（桶补满）。 */
    @Test
    void 时间流逝后自动解锁() {
        MockHttpServletRequest req = requestFrom("1.1.1.1");
        for (int i = 0; i < RateLimitRules.LOGIN_ACCOUNT.capacity(); i++) {
            guard.recordFailure(req, "alice");
        }
        assertTrue(guard.checkLocked(req, "alice").locked());
        // 推进一整个窗口
        limiter.advanceMillis(RateLimitRules.LOGIN_ACCOUNT.windowSeconds() * 1000L);
        assertFalse(guard.checkLocked(req, "alice").locked(), "窗口过去后应自动解锁");
    }

    // ---------------- 改密接口 ----------------

    @Test
    void 改密失败计数与清零() {
        Long userId = 7L;
        for (int i = 0; i < RateLimitRules.PASSWORD_ACCOUNT.capacity(); i++) {
            assertTrue(guard.peekPasswordAttempts(userId) > 0, "第 " + (i + 1) + " 次失败前还有额度");
            guard.recordPasswordFailure(userId);
        }
        assertTrue(guard.peekPasswordAttempts(userId) <= 0, "达限额后应无额度");

        guard.clearPasswordFailures(userId);
        assertEquals(RateLimitRules.PASSWORD_ACCOUNT.capacity(), guard.peekPasswordAttempts(userId));
    }
}
