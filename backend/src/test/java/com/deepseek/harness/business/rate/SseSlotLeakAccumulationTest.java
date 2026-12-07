package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 复现用户报的现象，并验证修复后不再泄漏。
 *
 * <h2>用户的原始描述</h2>
 *
 * <p>「我明明没有几个开启的会话，但连接数一直上升，还老是报 429。」
 * 上限是 20 条 SSE 连接，而他只是切换了几次会话。
 *
 * <p>下面用「反复切换无任务会话」这个动作模拟：每次切换都会新建一条 resume 流，
 * 而那条流没有进行中任务、会被立即收尾。
 *
 * <h2>为什么这条用例比「单次交接」的用例更有价值</h2>
 *
 * <p>泄漏的本质是<b>累积</b>：单次少还一个名额看不出来，切 20 次就撞上上限。
 * 只测单次释放决策，可能漏掉「稳定地少还一个」这种系统性偏差。
 */
class SseSlotLeakAccumulationTest {

    private RateLimitInterceptor interceptor;
    private AtomicInteger outstanding;

    /** 模拟 Redis 里的「当前占用名额数」。 */
    @BeforeEach
    void setUp() {
        outstanding = new AtomicInteger(0);
        HarnessProperties props = new HarnessProperties();
        props.getRateLimit().setEnabled(true);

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
                // 关键：这里就是「计数只增不减」的现场
                return outstanding.incrementAndGet() <= RateLimitRules.SSE_CONNECTIONS.capacity();
            }

            @Override
            public void releaseSlot(RateLimitRule rule, String keySuffix) {
                outstanding.decrementAndGet();
            }
        };

        ChatConcurrencyGuard guard = new ChatConcurrencyGuard(limiter, props);
        interceptor = new RateLimitInterceptor(limiter, props, guard);
    }

    /** 模拟一次「打开 resume 流但无进行中任务」的完整请求生命周期。 */
    private void oneResumeRequest(boolean confirmHandover) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setDispatcherType(jakarta.servlet.DispatcherType.REQUEST);
        req.setMethod("GET");
        req.setRequestURI("/api/v1/sessions/1/messages/resume");
        req.setAttribute(com.deepseek.harness.config.AuthFilter.ATTR_USER_ID, 7L);

        MockHttpServletResponse res = new MockHttpServletResponse();
        interceptor.preHandle(req, res, new Object());

        // Controller：拿到 emitter → 预登记 → 注册回调 → （可能）确认 → 立即收尾
        RateLimitInterceptor.markHandedOver(req);
        if (confirmHandover) {
            RateLimitInterceptor.confirmHandedOver(req);
        }
        // 「立即收尾」的流：回调不会触发，调用方撤销交接
        RateLimitInterceptor.revokeHandover(req);

        interceptor.afterCompletion(req, res, new Object(), null);
    }

    @Test
    void 切换二十次无任务会话_修复后不泄漏() throws Exception {
        // 用户「切了 20 次会话」——正好等于上限
        for (int i = 0; i < 20; i++) {
            oneResumeRequest(true);
        }

        assertEquals(0, outstanding.get(), "每次请求都应把名额还回去；若这里 >0 说明仍在泄漏，重启后才会累积到 429");
    }

    @Test
    void 切换一百次仍然不泄漏() throws Exception {
        for (int i = 0; i < 100; i++) {
            oneResumeRequest(true);
        }

        assertEquals(0, outstanding.get(), "泄漏是会累积的：100 次后必须仍然是 0");
    }

    @Test
    void 占位后直接抛异常也不泄漏() throws Exception {
        // 404/409/429 这类路径：根本没拿到 emitter
        for (int i = 0; i < 30; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.setDispatcherType(jakarta.servlet.DispatcherType.REQUEST);
            req.setMethod("GET");
            req.setRequestURI("/api/v1/sessions/1/messages/resume");
            req.setAttribute(com.deepseek.harness.config.AuthFilter.ATTR_USER_ID, 7L);

            MockHttpServletResponse res = new MockHttpServletResponse();
            interceptor.preHandle(req, res, new Object());
            // 直接抛（不交接）
            interceptor.afterCompletion(req, res, new Object(), new RuntimeException("404"));

            assertTrue(outstanding.get() <= 1, "异常路径必须每次都被兜底释放，实际累积：" + outstanding.get());
        }

        assertEquals(0, outstanding.get());
    }

    @Test
    void 存活的长连接不会被提前归还() throws Exception {
        // 这类请求：已确认交接，且流会长期存活（不撤销）
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setDispatcherType(jakarta.servlet.DispatcherType.REQUEST);
        req.setMethod("GET");
        req.setRequestURI("/api/v1/sessions/1/messages/resume");
        req.setAttribute(com.deepseek.harness.config.AuthFilter.ATTR_USER_ID, 7L);

        MockHttpServletResponse res = new MockHttpServletResponse();
        interceptor.preHandle(req, res, new Object());
        RateLimitInterceptor.markHandedOver(req);
        RateLimitInterceptor.confirmHandedOver(req);
        // 长连接：交接保留 → afterCompletion 不应释放
        interceptor.afterCompletion(req, res, new Object(), null);

        assertEquals(1, outstanding.get(), "长连接仍占用名额（由 emitter 回调在真正关闭时释放），不能提前归还");
    }
}
