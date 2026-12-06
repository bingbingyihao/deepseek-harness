package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.config.AuthFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 限流拦截器测试。
 *
 * <p>要钉住的关键行为：
 *
 * <ul>
 *   <li>只对<b>会开启新任务</b>的路径限流（{@code POST /messages}），
 *       {@code /messages/resume} 是续播已有任务、{@code /messages/stop} 是控制指令，
 *       都不该占并发名额——否则用户连「停止」都点不了；</li>
 *   <li>没有身份时不计数（本该 401 的请求不该消耗桶）；</li>
 *   <li>超限返回 429 且带 {@code Retry-After}。</li>
 * </ul>
 */
class RateLimitInterceptorTest {

    private HarnessProperties props;

    private InMemoryRateLimiter limiter;

    private RateLimitInterceptor interceptor;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        limiter = new InMemoryRateLimiter(props);
        interceptor = new RateLimitInterceptor(limiter, props);
    }

    private MockHttpServletRequest request(String method, String uri, Long userId) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        if (userId != null) {
            req.setAttribute(AuthFilter.ATTR_USER_ID, userId);
        }
        return req;
    }

    // ---------------- 路径判定 ----------------

    @Test
    void 识别SSE路径() {
        assertTrue(RateLimitInterceptor.isSsePath("/api/v1/sessions/12/messages/resume"));
        assertTrue(RateLimitInterceptor.isSsePath("/api/v1/teams/3/events"));
        assertTrue(RateLimitInterceptor.isSsePath("/api/v1/teams/events/all"));
        assertFalse(RateLimitInterceptor.isSsePath("/api/v1/sessions/12/messages"));
        assertFalse(RateLimitInterceptor.isSsePath("/api/v1/teams/3/status"));
    }

    /**
     * 只有 {@code POST .../messages} 算「开启新任务」。
     *
     * <p>{@code /messages/resume} 与 {@code /messages/stop} 绝不能算——
     * 前者是接回已有任务，后者是用户点「停止」。若它们也占名额，
     * 用户任务跑满后就再也停不掉了。
     */
    @Test
    void 识别开启任务的路径() {
        assertTrue(RateLimitInterceptor.isChatStartPath("/api/v1/sessions/12/messages"));
        assertFalse(RateLimitInterceptor.isChatStartPath("/api/v1/sessions/12/messages/resume"));
        assertFalse(RateLimitInterceptor.isChatStartPath("/api/v1/sessions/12/messages/stop"));
        assertFalse(RateLimitInterceptor.isChatStartPath("/api/v1/sessions/12/messages/supplement"));
        assertFalse(RateLimitInterceptor.isChatStartPath("/api/v1/sessions"));
    }

    // ---------------- 并发生成 ----------------

    @Test
    void 并发生成达上限后拒绝() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < RateLimitRules.CHAT_CONCURRENT.capacity(); i++) {
            MockHttpServletResponse resp = new MockHttpServletResponse();
            assertTrue(interceptor.preHandle(request("POST", uri, 1L), resp, new Object()), "第 " + (i + 1) + " 个任务应放行");
        }
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request("POST", uri, 1L), resp, new Object()), "超额任务应被拒");
        assertEquals(429, resp.getStatus());
        assertTrue(resp.getHeader("Retry-After") != null, "429 必须带 Retry-After");
    }

    /** 不同用户互不影响（这是「按用户限流」而非「全局限流」的核心断言）。 */
    @Test
    void 不同用户互不影响() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < RateLimitRules.CHAT_CONCURRENT.capacity(); i++) {
            interceptor.preHandle(request("POST", uri, 1L), new MockHttpServletResponse(), new Object());
        }
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request("POST", uri, 2L), resp, new Object()), "另一个用户不应受影响");
    }

    /** 释放后名额回收，可以继续发。 */
    @Test
    void 释放名额后可继续() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < RateLimitRules.CHAT_CONCURRENT.capacity(); i++) {
            interceptor.preHandle(request("POST", uri, 1L), new MockHttpServletResponse(), new Object());
        }
        limiter.releaseSlot(RateLimitRules.CHAT_CONCURRENT, "1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request("POST", uri, 1L), resp, new Object()), "释放后应能再发");
    }

    /** 续播不占并发名额（否则任务满时用户无法重连看进度）。 */
    @Test
    void 续播不占并发生成名额() throws Exception {
        // 先把并发生成打满
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < RateLimitRules.CHAT_CONCURRENT.capacity(); i++) {
            interceptor.preHandle(request("POST", uri, 1L), new MockHttpServletResponse(), new Object());
        }
        // 续播走的是 SSE 连接规则，与并发生成无关
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(
                interceptor.preHandle(request("GET", "/api/v1/sessions/12/messages/resume", 1L), resp, new Object()),
                "续播不应因并发生成满额而被拒");
    }

    // ---------------- SSE 连接 ----------------

    @Test
    void SSE连接达上限后拒绝() throws Exception {
        String uri = "/api/v1/sessions/12/messages/resume";
        for (int i = 0; i < RateLimitRules.SSE_CONNECTIONS.capacity(); i++) {
            assertTrue(
                    interceptor.preHandle(request("GET", uri, 1L), new MockHttpServletResponse(), new Object()),
                    "第 " + (i + 1) + " 条连接应放行");
        }
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request("GET", uri, 1L), resp, new Object()), "超额连接应被拒");
        assertEquals(429, resp.getStatus());
    }

    // ---------------- 不计数的情形 ----------------

    /** 没有身份时不计数：本该 401 的请求不该消耗桶（否则真用户被误限）。 */
    @Test
    void 没有身份时不计数() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < 100; i++) {
            assertTrue(
                    interceptor.preHandle(request("POST", uri, null), new MockHttpServletResponse(), new Object()),
                    "无身份请求应直接放行给鉴权守卫");
        }
        assertEquals(0, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "null"));
    }

    /** 预检不计数。 */
    @Test
    void 预检不计数() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < 100; i++) {
            assertTrue(interceptor.preHandle(request("OPTIONS", uri, 1L), new MockHttpServletResponse(), new Object()));
        }
        assertEquals(0, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"));
    }

    /** 总开关关闭时全部放行。 */
    @Test
    void 关闭限流时放行() throws Exception {
        props.getRateLimit().setEnabled(false);
        String uri = "/api/v1/sessions/12/messages";
        for (int i = 0; i < 100; i++) {
            assertTrue(interceptor.preHandle(request("POST", uri, 1L), new MockHttpServletResponse(), new Object()));
        }
    }
}
