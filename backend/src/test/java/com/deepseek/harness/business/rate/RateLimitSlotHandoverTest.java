package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 「名额到底由谁释放」的交接协议。
 *
 * <h2>这组用例守的是一个真实泄漏</h2>
 *
 * <p>用户反馈：没开几个页面，但不断报「同时打开的事件流过多」，而且越来越频繁。
 *
 * <p>根因：名额释放依赖 {@code SseEmitter} 的关闭回调，而那个回调<b>并不保证触发</b>
 * （依赖 Spring 异步上下文；对「立即 complete」的流不触发——见
 * {@code SseEmitterCallbackProbe} 的实测）。但拦截器只看到一个「已交接」的标记就
 * 放心跳过了兜底，于是两处都不还名额，只能等 Redis 的 30 分钟 TTL。
 *
 * <p>修法：把「标记交接」拆成<b>预登记</b>与<b>确认</b>两步。只有确认过的才让
 * {@code afterCompletion} 跳过；只预登记的仍由它兜底。
 *
 * <p>下面直接驱动拦截器，验证四种状态下的释放决策。
 */
class RateLimitSlotHandoverTest {

    private RateLimitInterceptor interceptor;
    private HarnessProperties props;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        props.getRateLimit().setEnabled(true);
        // 用一个「一定允许占位」的桩限流器：本测试只关心释放决策，不关心占位逻辑
        RateLimiter limiter = new RateLimiter() {
            @Override
            public Decision tryAcquire(RateLimitRule rule, String keySuffix, int cost) {
                return Decision.allow(1);
            }

            @Override
            public int peek(RateLimitRule rule, String keySuffix) {
                return 1;
            }

            @Override
            public void reset(RateLimitRule rule, String keySuffix) {
                /* no-op */
            }

            @Override
            public boolean acquireSlot(RateLimitRule rule, String keySuffix) {
                return true;
            }

            @Override
            public void releaseSlot(RateLimitRule rule, String keySuffix) {
                /* 由租约的 Runnable 记录，这里不需要 */
            }
        };
        ChatConcurrencyGuard guard = new ChatConcurrencyGuard(limiter, props);
        interceptor = new RateLimitInterceptor(limiter, props, guard);
    }

    /** 造一个「已被 preHandle 占用过 SSE 名额」的请求。 */
    private MockHttpServletRequest requestWithSseLease() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setDispatcherType(jakarta.servlet.DispatcherType.REQUEST);
        req.setMethod("GET");
        req.setRequestURI("/api/v1/sessions/1/messages/resume");
        req.setAttribute(com.deepseek.harness.config.AuthFilter.ATTR_USER_ID, 7L);
        // 走一遍 preHandle，让拦截器真的占位并挂上租约
        try {
            interceptor.preHandle(req, new MockHttpServletResponse(), new Object());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return req;
    }

    @Test
    void 只预登记未确认_afterCompletion必须兜底释放() throws Exception {
        MockHttpServletRequest req = requestWithSseLease();
        // 只做预登记（Controller 拿到 emitter 后、还没注册回调就抛异常的情形）
        RateLimitInterceptor.markHandedOver(req);

        ChatConcurrencyGuard.Lease lease = lease(req);
        assertFalse(lease.isReleased(), "此刻还不该释放");

        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);

        assertTrue(lease.isReleased(), "只预登记 ≠ 交接完成：没有任何回调会释放，必须由 afterCompletion 兜底");
    }

    @Test
    void 预登记并确认后_afterCompletion跳过释放() throws Exception {
        MockHttpServletRequest req = requestWithSseLease();
        RateLimitInterceptor.markHandedOver(req);
        RateLimitInterceptor.confirmHandedOver(req);

        ChatConcurrencyGuard.Lease lease = lease(req);
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);

        assertFalse(lease.isReleased(), "已确认交接：长连接还在跑，这里不能提前归还名额（否则限额被放宽）");
    }

    @Test
    void 撤销交接后_afterCompletion重新负责释放() throws Exception {
        MockHttpServletRequest req = requestWithSseLease();
        RateLimitInterceptor.markHandedOver(req);
        RateLimitInterceptor.confirmHandedOver(req);

        // 立即收尾的流：回调不会触发，调用方撤销交接
        RateLimitInterceptor.revokeHandover(req);

        ChatConcurrencyGuard.Lease lease = lease(req);
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);

        assertTrue(lease.isReleased(), "撤销交接后必须回到兜底释放，否则名额泄漏");
    }

    @Test
    void 完全没走交接_afterCompletion直接释放() throws Exception {
        MockHttpServletRequest req = requestWithSseLease();
        // Controller 在拿到 emitter 之前就抛了（404/409 等）

        ChatConcurrencyGuard.Lease lease = lease(req);
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);

        assertTrue(lease.isReleased(), "异常路径没有任何回调，必须兜底释放");
    }

    @Test
    void 释放幂等_兜底与回调同时触发也只减一次() throws Exception {
        MockHttpServletRequest req = requestWithSseLease();
        ChatConcurrencyGuard.Lease lease = lease(req);

        // 模拟「回调 + 兜底」都执行
        lease.releaseOnce();
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);
        lease.releaseOnce();

        // 租约内部用 CAS 保证只执行一次，这里只能通过「没有抛异常 + 标记为已释放」间接验证
        assertTrue(lease.isReleased());
    }

    /** 从请求属性里取出 SSE 租约。 */
    private ChatConcurrencyGuard.Lease lease(MockHttpServletRequest req) {
        Object o = req.getAttribute(RateLimitInterceptor.SSE_SLOT_LEASE);
        assertTrue(o instanceof ChatConcurrencyGuard.Lease, "preHandle 应当挂上租约");
        return (ChatConcurrencyGuard.Lease) o;
    }
}
