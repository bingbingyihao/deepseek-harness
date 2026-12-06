package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.controller.AuthController;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.BizException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 「Redis 不可用时登录必须明确拒绝」的回归测试。
 *
 * <p><b>这条测试来自一次真实缺陷</b>：最初 {@code peek()} 在 Redis 故障时兜底返回「满桶」，
 * 于是登录守卫认为「没被限流」而放行到 BCrypt，最终返回<b>「用户名或口令错误」</b>。
 * 后果有两层：
 *
 * <ul>
 *   <li>用户看到的是「你口令输错了」——完全误导，他其实是 Redis 挂了；</li>
 *   <li>撞库防护在最需要生效的时刻<b>静默失效</b>：Redis 挂了，限流就不存在了。</li>
 * </ul>
 *
 * <p>现在约定 {@code peek()} 返回<b>负数</b>表示「取不到数据」，
 * 登录守卫据此返回「限流组件不可用」，Controller 转成 503。
 */
class LoginFailClosedWhenRedisDownTest {

    /** 模拟 Redis 不可用的限流器：所有操作都失败。 */
    private static final class BrokenRateLimiter implements RateLimiter {

        @Override
        public Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost) {
            return rule.failClosed() ? Decision.deny(0, 30) : Decision.allow(rule.capacity());
        }

        @Override
        public int peek(RateLimitRule rule, String keySuffix) {
            // 关键：返回负数表示「取不到数据」，而不是返回满桶
            return -1;
        }

        @Override
        public void reset(RateLimitRule rule, String keySuffix) {
            // 无操作
        }

        @Override
        public boolean acquireSlot(RateLimitRule rule, String keySuffix) {
            return true;
        }

        @Override
        public void releaseSlot(RateLimitRule rule, String keySuffix) {
            // 无操作
        }
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        req.setRemoteAddr("1.2.3.4");
        return req;
    }

    /** 守卫必须报出「限流组件不可用」，而不是「已锁定/未锁定」。 */
    @Test
    void Redis不可用时守卫报告limiterDown() {
        HarnessProperties props = new HarnessProperties();
        LoginAttemptGuard guard = new LoginAttemptGuard(new BrokenRateLimiter(), new ClientIpResolver(props), props);

        LoginAttemptGuard.LockState state = guard.checkLocked(request(), "alice");
        assertTrue(state.locked(), "Redis 不可用时不应放行登录");
        assertTrue(state.limiterDown(), "必须标记为「限流组件不可用」，以便给出准确文案");
    }

    /**
     * Controller 层必须转成 503，且文案要说明是「服务不可用」。
     *
     * <p>这是本测试的核心：断言<b>不是</b> 401（口令错误）。
     */
    @Test
    void 登录在Redis不可用时返回503而非401() {
        HarnessProperties props = new HarnessProperties();
        LoginAttemptGuard guard = new LoginAttemptGuard(new BrokenRateLimiter(), new ClientIpResolver(props), props);

        // authenticate 一旦被调用就说明「放行到 BCrypt」了——这里让它直接失败以暴露问题
        UserService userService = new UserService(null) {
            @Override
            public SysUser authenticate(String username, String rawPassword) {
                throw new BizException(401, "用户名或口令错误");
            }
        };

        AuthController controller = new AuthController(
                userService,
                com.deepseek.harness.business.session.TestTokens.tokenService(props),
                guard,
                new com.deepseek.harness.business.session.InMemorySessionStore());

        BizException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                BizException.class, () -> controller.login(new AuthController.LoginDTO("alice", "pw"), request()));

        assertEquals(503, thrown.getCode(), "Redis 不可用时登录必须是 503，不能是 401（会误导成口令错误）");
        assertTrue(
                thrown.getMessage().contains("限流") || thrown.getMessage().contains("稍后"),
                "文案要说明是服务暂时不可用，实际: " + thrown.getMessage());
        assertFalse(thrown.getMessage().contains("口令错误"), "绝不能伪装成口令错误");
    }

    /** 正常（Redis 可用）时不应误报 limiterDown。 */
    @Test
    void Redis正常时不报limiterDown() {
        HarnessProperties props = new HarnessProperties();
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(props);
        LoginAttemptGuard guard = new LoginAttemptGuard(limiter, new ClientIpResolver(props), props);

        LoginAttemptGuard.LockState state = guard.checkLocked(request(), "alice");
        assertFalse(state.limiterDown());
        assertFalse(state.locked());
    }
}
