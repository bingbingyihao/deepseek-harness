package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.DispatcherType;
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
        interceptor = new RateLimitInterceptor(limiter, props, new ChatConcurrencyGuard(limiter, props));
    }

    private MockHttpServletRequest request(String method, String uri, Long userId) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        // 默认按「客户端真正发起的这一次」构造：异步派发的用例会显式改掉它。
        req.setDispatcherType(DispatcherType.REQUEST);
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

    // ---------------- 名额泄漏（这两个用例钉住的就是「会话删了还提示最多 3 个并发」） ----------------

    /**
     * 异步派发不能再占一次名额。
     *
     * <p>SSE 请求会经历两次派发：REQUEST 进 Controller 拿 emitter，结束后容器再以 ASYNC
     * 补一次收尾。若 ASYNC 也占位，一次对话会吃掉 2 个名额而关闭回调只还 1 个，
     * 每轮净泄漏 1 个——聊 3 轮后该用户永久被拒，且<b>与是否还有会话、任务在不在跑都无关</b>。
     */
    @Test
    void 异步派发不重复占名额() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        MockHttpServletRequest first = request("POST", uri, 1L);
        assertTrue(interceptor.preHandle(first, new MockHttpServletResponse(), new Object()));
        assertEquals(1, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"), "REQUEST 派发应占 1 个名额");

        // 同一次请求的 ASYNC 收尾派发：属性还在，但不应再占名额
        MockHttpServletRequest async = request("POST", uri, 1L);
        async.setDispatcherType(DispatcherType.ASYNC);
        assertTrue(interceptor.preHandle(async, new MockHttpServletResponse(), new Object()));
        assertEquals(1, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"), "ASYNC 派发不能重复占位");
    }

    /**
     * 占位后若请求异常结束（没拿到 emitter），名额必须被兜底归还。
     *
     * <p>这是第二条泄漏来源：{@code sessionService.require} 抛 404/403、
     * 同会话并发抛 409、全局许可抛 429 都在「占位之后、注册关闭回调之前」。
     * 没有 {@code afterCompletion} 兜底时，每失败一次就永久吃掉一个名额。
     */
    @Test
    void 请求异常结束时归名额() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        MockHttpServletRequest req = request("POST", uri, 1L);
        assertTrue(interceptor.preHandle(req, new MockHttpServletResponse(), new Object()));
        assertEquals(1, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"));

        // 异常路径：Controller 从未接管（没有 markHandedOver）
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), new RuntimeException("boom"));
        assertEquals(0, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"), "异常结束必须归还名额");
    }

    /**
     * 已交给 emitter 的长连接，{@code afterCompletion} 不能提前归还名额。
     *
     * <p>否则任务还在跑、名额已经还了，限额等于失效（同一用户能开无限个并发任务）。
     */
    @Test
    void 已交接的名额不由afterCompletion提前归还() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        MockHttpServletRequest req = request("POST", uri, 1L);
        assertTrue(interceptor.preHandle(req, new MockHttpServletResponse(), new Object()));

        // Controller 成功接管：注册了 emitter 关闭回调
        RateLimitInterceptor.markHandedOver(req);
        // 新协议要求「预登记 + 确认」两步：只预登记会被 afterCompletion 兜底释放
        // （那正是「连接数只涨不落」泄漏的修法，见 RateLimitSlotHandoverTest）
        RateLimitInterceptor.confirmHandedOver(req);
        interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), null);
        assertEquals(1, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"), "长连接未结束前不能归还名额");
    }

    /**
     * 反复「发起 → 异常结束」不应累积泄漏。
     *
     * <p>这条直接复现用户报的现象：连续多轮之后仍能正常发起，而不是在第 4 轮被拒。
     */
    @Test
    void 反复异常结束不累积泄漏() throws Exception {
        String uri = "/api/v1/sessions/12/messages";
        int rounds = RateLimitRules.CHAT_CONCURRENT.capacity() * 3;
        for (int i = 0; i < rounds; i++) {
            MockHttpServletRequest req = request("POST", uri, 1L);
            assertTrue(
                    interceptor.preHandle(req, new MockHttpServletResponse(), new Object()),
                    "第 " + (i + 1) + " 轮应放行（名额不该被前几轮泄漏吃掉）");
            interceptor.afterCompletion(req, new MockHttpServletResponse(), new Object(), new RuntimeException("x"));
        }
        assertEquals(0, limiter.slotCount(RateLimitRules.CHAT_CONCURRENT, "1"), "全部结束后名额应回到 0");
    }
}
