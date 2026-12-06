package com.deepseek.harness.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.business.session.InMemorySessionStore;
import com.deepseek.harness.business.session.TestTokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link AuthFilter} 的会话校验测试。
 *
 * <p><b>本类最重要的是「401 与 503 的区分」</b>：
 *
 * <ul>
 *   <li>会话<b>确认不存在</b>（登出 / 被吊销 / 历史令牌）→ <b>401</b>，
 *       前端清登录态、跳登录页 —— 这是对的；</li>
 *   <li>会话存储<b>不可用</b> → <b>503</b>，前端<b>保留</b>登录态、提示稍后重试。</li>
 * </ul>
 *
 * <p>若把后者写成 401，Redis 抖动几秒就会让全员被踢回登录页，
 * 而他们的令牌其实完好——这既是误导，也造成集体重新登录。
 * 这与限流分支里「Redis 挂了不能伪装成口令错误」是同一条原则。
 */
class AuthFilterSessionTest {

    private static final class RecordingChain implements FilterChain {
        boolean invoked;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            invoked = true;
        }
    }

    private HarnessProperties props;

    private TokenService tokens;

    private InMemorySessionStore store;

    @BeforeEach
    void setUp() {
        props = TestTokens.props(TestTokens.TEST_SECRET);
        tokens = TestTokens.tokenService(props);
        store = new InMemorySessionStore();
    }

    /** 用户桩：始终返回一个启用的管理员。 */
    private UserService userStub() {
        return new UserService(null) {
            @Override
            public SysUser findById(Long id) {
                SysUser u = new SysUser();
                u.setId(id);
                u.setUsername("alice");
                u.setRole(SysUser.ROLE_ADMIN);
                u.setStatus(SysUser.STATUS_ENABLED);
                u.setTokenVersion(0);
                return u;
            }
        };
    }

    private AuthFilter filter() {
        return new AuthFilter(props, tokens, userStub(), store);
    }

    private MockHttpServletRequest requestWithToken(String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/sessions");
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("Host", "localhost:8080");
        if (token != null) {
            req.addHeader(AuthFilter.TOKEN_HEADER, token);
        }
        return req;
    }

    /** 先建会话，再签发带该 sid 的令牌（模拟一次真实登录）。 */
    private String loginAndGetToken(String sid) {
        store.create(sid, 7L, "alice", 0, 3_600_000L);
        return tokens.issue(7L, "alice", 0, sid);
    }

    // ---------------- 正常路径 ----------------

    @Test
    void 会话有效的令牌放行() throws Exception {
        String token = loginAndGetToken("sid-ok");
        MockHttpServletRequest req = requestWithToken(token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();

        filter().doFilter(req, resp, chain);

        assertTrue(chain.invoked, "会话有效应放行");
        assertEquals(7L, req.getAttribute(AuthFilter.ATTR_USER_ID));
        assertEquals("sid-ok", req.getAttribute(AuthFilter.ATTR_SESSION_ID), "必须把 sid 传给 Controller");
    }

    // ---------------- 401：会话确认不存在 ----------------

    /** 登出（吊销会话）后，同一枚令牌立刻失效。 */
    @Test
    void 登出后令牌立即失效返回401() throws Exception {
        String token = loginAndGetToken("sid-logout");
        store.revoke("sid-logout");

        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(token), resp, chain);

        assertEquals(401, resp.getStatus(), "会话被吊销后应 401");
        assertFalse(chain.invoked);
    }

    /** 管理员强制下线（吊销该用户全部会话）后，令牌同样失效。 */
    @Test
    void 强制下线后令牌失效返回401() throws Exception {
        String token = loginAndGetToken("sid-kick");
        store.revokeAllOfUser(7L);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(token), resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.invoked);
    }

    /**
     * 升级前签发的老令牌（无 sid）：Redis 里必然没有会话，按 401 处理。
     *
     * <p>这是本分支唯一的一次性代价，必须在测试里写明，避免被当成 bug「修」回去。
     */
    @Test
    void 无sid的历史令牌返回401() throws Exception {
        // 手工构造一个不带 sid 的令牌：模拟升级前签发的令牌
        String legacy = tokens.issue(7L, "alice", 0, null);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(legacy), resp, chain);

        assertEquals(401, resp.getStatus(), "老令牌没有会话，必须按未登录处理");
        assertFalse(chain.invoked);
    }

    /** 完全没带令牌：401（且不应该去查 Redis）。 */
    @Test
    void 未携带令牌返回401() throws Exception {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(null), resp, chain);

        assertEquals(401, resp.getStatus());
        assertFalse(chain.invoked);
    }

    // ---------------- 503：存储不可用 ----------------

    /**
     * 本类的核心用例：Redis 不可用时返回 503，<b>不是 401</b>。
     *
     * <p>503 让前端保留登录态并稍后重试；401 会让所有人被踢回登录页。
     */
    @Test
    void 会话存储不可用时返回503而不是401() throws Exception {
        String token = loginAndGetToken("sid-down");
        store.setDown(true);

        MockHttpServletRequest req = requestWithToken(token);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(req, resp, chain);

        assertEquals(503, resp.getStatus(), "存储不可用必须是 503（服务不可用），不能是 401（登录失效）");
        assertFalse(chain.invoked);
        assertNull(req.getAttribute(AuthFilter.ATTR_USER_ID), "不可用时不该设置身份");
        // 响应体要说明「你的登录状态未失效」，否则用户会以为自己被踢了
        String body = resp.getContentAsString();
        assertTrue(body.contains("未失效") || body.contains("稍后"), "文案应说明是服务问题而非登录失效: " + body);
    }

    // ---------------- 回滚开关 ----------------

    /**
     * {@code session.required=false}：退回纯签名校验。
     *
     * <p>这是排障/回滚路径：此时不查 Redis，因此 Redis 挂了也能用，
     * 代价是登出与强制下线失效（启动时会打 WARN）。
     */
    @Test
    void 关闭会话校验后退回纯签名校验() throws Exception {
        props.getSession().setRequired(false);
        String token = tokens.issue(7L, "alice", 0, "sid-anything");

        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(token), resp, chain);

        assertTrue(chain.invoked, "关闭会话校验后应放行（不再查 Redis）");
    }

    /** 关闭会话校验时，Redis 挂掉也不影响（这是回滚手段的意义）。 */
    @Test
    void 关闭会话校验后Redis不可用也能通过() throws Exception {
        props.getSession().setRequired(false);
        store.setDown(true);
        String token = tokens.issue(7L, "alice", 0, "sid-anything");

        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter().doFilter(requestWithToken(token), resp, chain);

        assertTrue(chain.invoked);
    }
}
