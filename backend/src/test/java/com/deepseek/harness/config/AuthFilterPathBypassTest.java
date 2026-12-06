package com.deepseek.harness.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link AuthFilter} 的路径绕过回归测试。
 *
 * <p><b>这个测试类存在的唯一理由</b>：AuthFilter 曾经用未解码的 {@code getRequestURI()}
 * 判断「是不是 /api 请求」，于是 {@code /%61pi/v1/sessions} 这类变形会被当成
 * 「非 API 请求」而<b>整体放行</b>，请求却照样路由到 Controller。
 * 实测后果是未登录即可读取全部会话、后台账号列表、服务器清单与任意目录的文件列表。
 *
 * <p>而这类洞<b>编译期完全发现不了，肉眼测试也看不出来</b>——正常的 URL 工作得好好的。
 * 所以必须用「变形向量 + 断言 401」把它钉死，防止将来以任何形式回归。
 *
 * <p>更深一层的教训：{@code LocalAccessFilter} 早就踩过同一个坑并写了测试，
 * 但新增的 {@code AuthFilter} 没有复用那份经验，于是同一个洞在业务层复发了。
 * 现在两者共用 {@code RequestPaths}，并且各有各的回归用例。
 */
class AuthFilterPathBypassTest {

    /** 记录是否已放行到下游。 */
    private static final class RecordingChain implements FilterChain {
        boolean invoked;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            invoked = true;
        }
    }

    /** 登录态开启（默认值），令牌服务用固定密钥。 */
    private HarnessProperties props() {
        HarnessProperties props = new HarnessProperties();
        props.setLoginRequired(true);
        // 固定密钥：让道具令牌（伪造的）稳定地校验失败
        props.setAuthToken("test-signing-key");
        return props;
    }

    /** 用户服务桩：findById 恒返回 null，因此任何令牌都会在「用户不存在」处被拒。 */
    private UserService userStub() {
        return new UserService(null) {
            @Override
            public SysUser findById(Long id) {
                return null;
            }
        };
    }

    private AuthFilter filter(HarnessProperties props) {
        return new AuthFilter(
                props,
                com.deepseek.harness.business.session.TestTokens.tokenService(props),
                userStub(),
                new com.deepseek.harness.business.session.InMemorySessionStore());
    }

    private MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("Host", "localhost:8080");
        return req;
    }

    /** 断言「未携带令牌时必须 401 且不放行」。 */
    private void assertBlocked(String uri) throws Exception {
        HarnessProperties props = props();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter(props).doFilter(request("GET", uri), resp, chain);
        assertEquals(401, resp.getStatus(), "未拦截的路径: " + uri);
        assertFalse(chain.invoked, "不应放行到下游: " + uri);
    }

    // ---------------- 核心回归：路径变形不得绕过登录校验 ----------------

    @Test
    void 明文业务路径必须要求登录() throws Exception {
        assertBlocked("/api/v1/sessions");
        assertBlocked("/api/v1/sessions/1/messages");
        assertBlocked("/api/v1/config");
    }

    @Test
    void 百分号编码首段不能绕过() throws Exception {
        assertBlocked("/%61pi/v1/sessions");
        assertBlocked("/a%70i/v1/sessions");
        assertBlocked("/ap%69/v1/sessions");
        assertBlocked("/%61%70%69/v1/sessions");
    }

    @Test
    void matrix参数不能绕过() throws Exception {
        assertBlocked("/api;x/v1/sessions");
        assertBlocked("/api;/v1/sessions");
        assertBlocked("/api/v1/sessions;jsessionid=abc");
    }

    @Test
    void 点段归一化不能绕过() throws Exception {
        assertBlocked("/foo/../api/v1/sessions");
        assertBlocked("/api/./v1/sessions");
        assertBlocked("/api/v1/x/../sessions");
    }

    @Test
    void 编码的点段不能绕过() throws Exception {
        assertBlocked("/api/v1/x/%2e%2e/sessions");
    }

    @Test
    void 反斜杠与多重斜杠不能绕过() throws Exception {
        assertBlocked("/api\\v1\\sessions");
        assertBlocked("//api/v1/sessions");
    }

    /** 后台接口同样不能被编码绕过（角色校验在登录之后，登录都不能绕，角色更无从谈起）。 */
    @Test
    void 后台接口的变形同样被拦截() throws Exception {
        assertBlocked("/api/v1/admin/users");
        assertBlocked("/%61pi/v1/admin/users");
        assertBlocked("/api;x/v1/admin/users");
    }

    // ---------------- 白名单仍然生效（避免修成「全拦」） ----------------

    @Test
    void 健康检查与登录接口免登录() throws Exception {
        for (String uri : new String[] {"/api/v1/auth/health", "/api/v1/auth/login"}) {
            HarnessProperties props = props();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            RecordingChain chain = new RecordingChain();
            filter(props).doFilter(request("POST", uri), resp, chain);
            assertTrue(chain.invoked, "应放行: " + uri);
        }
    }

    /** 白名单本身也不能被变形绕过：/api/v1/auth/login/../me 必须仍然要求登录。 */
    @Test
    void 白名单不被点段扩大范围() throws Exception {
        assertBlocked("/api/v1/auth/login/../me");
    }

    /** 非 /api 路径不归本过滤器管（静态资源、前端路由、/error 转发）。 */
    @Test
    void 非Api路径放行给后续处理() throws Exception {
        HarnessProperties props = props();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter(props).doFilter(request("GET", "/index.html"), resp, chain);
        assertTrue(chain.invoked);
    }

    /** OPTIONS 预检不触达业务方法，放行不构成绕过。 */
    @Test
    void 预检请求放行() throws Exception {
        HarnessProperties props = props();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter(props).doFilter(request("OPTIONS", "/api/v1/sessions"), resp, chain);
        assertTrue(chain.invoked);
    }

    // ---------------- 令牌形态 ----------------

    /** 伪造令牌（签名不符）必须 401，且不能因为「格式像」就放行。 */
    @Test
    void 伪造令牌被拒() throws Exception {
        HarnessProperties props = props();
        MockHttpServletRequest req = request("GET", "/api/v1/sessions");
        req.addHeader(AuthFilter.TOKEN_HEADER, "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOjF9.forged");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter(props).doFilter(req, resp, chain);
        assertEquals(401, resp.getStatus());
        assertFalse(chain.invoked);
    }

    /**
     * 下载令牌只能用于下载类路径。
     *
     * <p>它会被拼进 URL（{@code <img src>} 加不上请求头），必然进入访问日志与浏览器历史。
     * 若不限作用域，这枚 60 秒令牌就是一个通用令牌。
     */
    @Test
    void 下载令牌不能在业务接口上使用() throws Exception {
        HarnessProperties props = props();
        TokenService tokens = com.deepseek.harness.business.session.TestTokens.tokenService(props);
        var sessionStore = new com.deepseek.harness.business.session.InMemorySessionStore();
        // 先建一个真实会话：下载令牌必须带 sid，且 Redis 里要有对应会话才能通过校验
        sessionStore.create("sid-dl", 1L, "u", 0, 3_600_000L);
        String downloadToken = tokens.issueShortLived(1L, "u", 0, "sid-dl", 60);

        // 用真实用户服务桩之外的路：这里只关心「是否被作用域拦住」，故用户不存在也无所谓，
        // 但为了让断言精确，给一个能通过 findById 的桩。
        UserService stub = new UserService(null) {
            @Override
            public SysUser findById(Long id) {
                SysUser u = new SysUser();
                u.setId(id);
                u.setUsername("u");
                u.setRole(SysUser.ROLE_ADMIN);
                u.setStatus(SysUser.STATUS_ENABLED);
                u.setTokenVersion(0);
                return u;
            }
        };
        AuthFilter filter = new AuthFilter(props, tokens, stub, sessionStore);

        MockHttpServletRequest biz = request("GET", "/api/v1/sessions");
        biz.addHeader(AuthFilter.TOKEN_HEADER, downloadToken);
        MockHttpServletResponse bizResp = new MockHttpServletResponse();
        RecordingChain bizChain = new RecordingChain();
        filter.doFilter(biz, bizResp, bizChain);
        assertEquals(401, bizResp.getStatus(), "下载令牌不应能调用业务接口");
        assertFalse(bizChain.invoked);

        // 下载类路径上则应当放行（query 参数形式，模拟 <img src>）
        MockHttpServletRequest dl = request("GET", "/api/v1/files/preview");
        dl.addParameter(AuthFilter.TOKEN_QUERY_PARAM, downloadToken);
        dl.addParameter("root", "/tmp");
        dl.addParameter("path", "/tmp/a.png");
        MockHttpServletResponse dlResp = new MockHttpServletResponse();
        RecordingChain dlChain = new RecordingChain();
        filter.doFilter(dl, dlResp, dlChain);
        assertTrue(dlChain.invoked, "下载令牌应能在下载类路径上使用");
        assertEquals(1L, dl.getAttribute(AuthFilter.ATTR_USER_ID));
    }
    /** 下载令牌也不能靠 GET 之外的写方法 + 查询参数混过去。 */
    @Test
    void 写方法不接受查询参数令牌() throws Exception {
        HarnessProperties props = props();
        MockHttpServletRequest req = request("POST", "/api/v1/files/export");
        req.addParameter(AuthFilter.TOKEN_QUERY_PARAM, "anything");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter(props).doFilter(req, resp, chain);
        assertEquals(401, resp.getStatus());
        assertFalse(chain.invoked);
    }

    // ---------------- loginRequired=false 的过渡模式 ----------------

    /**
     * 关掉登录校验时，业务接口放行（过渡能力），但<b>后台接口仍然要求 admin</b>。
     *
     * <p>这是文档承诺过的语义：「它不等于后台免登录」。此前实现是直接 return，
     * 顺带把后台也开了出去。
     */
    @Test
    void 关闭登录校验时后台仍需管理员() throws Exception {
        HarnessProperties props = props();
        props.setLoginRequired(false);

        MockHttpServletResponse bizResp = new MockHttpServletResponse();
        RecordingChain bizChain = new RecordingChain();
        filter(props).doFilter(request("GET", "/api/v1/sessions"), bizResp, bizChain);
        assertTrue(bizChain.invoked, "过渡模式下业务接口应放行");

        MockHttpServletResponse adminResp = new MockHttpServletResponse();
        RecordingChain adminChain = new RecordingChain();
        filter(props).doFilter(request("GET", "/api/v1/admin/users"), adminResp, adminChain);
        assertEquals(403, adminResp.getStatus(), "过渡模式下后台接口仍须管理员身份");
        assertFalse(adminChain.invoked);
        assertNull(adminResp.getHeader("X-Should-Not-Exist"));
    }
}
