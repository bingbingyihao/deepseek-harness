package com.deepseek.harness.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.deepseek.harness.business.config.HarnessProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 本地访问控制过滤器测试。
 *
 * <p>覆盖 P0-1：过滤器曾用未解码的 {@code getRequestURI()} 判断是否 /api 前缀，而 Tomcat 在路由阶段
 * 会解码 {@code %61pi} → {@code api} 并正常分发到控制器，导致「过滤器看到非 /api 而整体放行、
 * 控制器照常执行」——Token/Host/Origin 三道防线同时失效。本测试对编码变体逐一断言必须被拦截，
 * 防止该缺陷以任何形式回归。
 */
class LocalAccessFilterTest {

    /** 记录是否已放行到下游。 */
    private static final class RecordingChain implements FilterChain {
        boolean invoked;

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
            invoked = true;
        }
    }

    private HarnessProperties propsWithToken(String token) {
        HarnessProperties props = new HarnessProperties();
        props.setAuthToken(token);
        return props;
    }

    /** 回环来源 + 合法 Host：把变量收敛到「路径编码」这一个维度上。 */
    private MockHttpServletRequest request(String method, String uri) {
        return request(method, uri, "localhost:8080");
    }

    /**
     * 回环来源 + 指定 Host。
     *
     * <p>Host 必须在此处一次给定：{@code MockHttpServletRequest.addHeader} 是<b>追加</b>语义，
     * 若先加合法 Host 再追加伪造 Host，{@code getHeader("Host")} 只会返回第一个（合法值），
     * 断言就会在「Host 校验根本未被触发」的情况下消失。
     */
    private MockHttpServletRequest request(String method, String uri, String host) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr("127.0.0.1");
        if (host != null) {
            req.addHeader("Host", host);
        }
        return req;
    }

    private void assertBlocked(int expectedStatus, String uri, String token) throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(token));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("GET", uri), resp, chain);
        assertEquals(expectedStatus, resp.getStatus(), "未拦截的路径: " + uri);
        assertEquals(false, chain.invoked, "不应放行到下游: " + uri);
    }

    @Test
    void 未携带令牌时被拒绝() throws Exception {
        assertBlocked(401, "/api/v1/config", "secret-token");
    }

    @Test
    void 携带正确令牌时放行() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletRequest req = request("GET", "/api/v1/config");
        req.addHeader("X-Harness-Token", "secret-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(true, chain.invoked);
    }

    /**
     * 核心回归：URL 编码变体必须与明文路径受到同样处理。
     *
     * <p>这些路径由 Tomcat 解码后仍会路由到同一控制器，若过滤器按「未解码路径不匹配 /api 前缀
     * 就放行」判断，就会带着完整的高权限能力落到控制器上。
     */
    @Test
    void 编码路径不能绕过令牌校验() throws Exception {
        for (String uri : new String[] {
            "/%61pi/v1/config", // a → %61
            "/a%70i/v1/config", // p → %70
            "/ap%69/v1/config", // i → %69
            "/%61%70%69/v1/config", // api 全编码
            "/api/v1/%63onfig" // 段内编码
        }) {
            assertBlocked(401, uri, "secret-token");
        }
    }

    /** 编码路径 + 伪造 Host：Host 防线同样不能被绕过。 */
    @Test
    void 编码路径不能绕过Host校验() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(""));
        MockHttpServletRequest req = request("GET", "/%61pi/v1/config", "evil.example.com");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(403, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** 编码路径 + 非白名单 Origin：Origin 防线同样不能被绕过。 */
    @Test
    void 编码路径不能绕过Origin校验() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(""));
        MockHttpServletRequest req = request("GET", "/%61pi/v1/config");
        req.addHeader("Origin", "http://evil.example.com");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(403, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** 非 /api 路径默认同样受保护（fail-closed：豁免需显式配置）。 */
    @Test
    void 非Api路径默认也需要令牌() throws Exception {
        assertBlocked(401, "/actuator/health", "secret-token");
        assertBlocked(401, "/", "secret-token");
    }

    /** 显式配置的豁免路径才放行。 */
    @Test
    void 显式豁免路径放行() throws Exception {
        HarnessProperties props = propsWithToken("secret-token");
        props.setAuthExemptPaths(List.of("/actuator/health"));
        LocalAccessFilter filter = new LocalAccessFilter(props);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("GET", "/actuator/health"), resp, chain);
        assertDoesNotThrow(() -> {});
        assertEquals(true, chain.invoked);
    }

    /** 豁免路径不得通过编码绕过（前缀判定基于解码后路径）。 */
    @Test
    void 豁免路径不因编码而扩大范围() throws Exception {
        HarnessProperties props = propsWithToken("");
        props.setAuthExemptPaths(List.of("/public"));
        LocalAccessFilter filter = new LocalAccessFilter(props);
        MockHttpServletRequest req = request("GET", "/%70ublic/../api/v1/config", "evil.example.com");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(403, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** OPTIONS 预检不触达控制器，放行不构成绕过（保持既有 CORS 行为）。 */
    @Test
    void 预检请求放行() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("OPTIONS", "/api/v1/config"), resp, chain);
        assertEquals(true, chain.invoked);
    }

    /** 无令牌配置（开发直连模式）下，回环 Host/Origin 合法即放行。 */
    @Test
    void 未配置令牌时放行合法本地请求() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(""));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("GET", "/api/v1/config"), resp, chain);
        assertEquals(true, chain.invoked);
    }

    /** 未配置令牌但 Host 非法时仍拒绝（Host 防线独立于令牌）。 */
    @Test
    void 未配置令牌时Host校验仍生效() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(""));
        MockHttpServletRequest req = request("GET", "/api/v1/config", "evil.example.com");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(403, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** 非回环来源不受 Host/Origin 白名单约束（白名单只针对浏览器与其 DNS Rebinding 场景）。 */
    @Test
    void 非回环来源不触发Host与Origin校验() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken(""));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/config");
        req.setRemoteAddr("10.0.0.9");
        req.addHeader("Host", "internal.example.com");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(req, resp, chain);
        assertEquals(true, chain.invoked);
    }

    /** 非法百分号转义不应导致放行（解不出来就按完整校验处理）。 */
    @Test
    void 非法转义不放行() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("GET", "/api/v1/%zz"), resp, chain);
        assertEquals(401, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** 反斜杠写法不得被当作「非 API 路径」而跳过校验。 */
    @Test
    void 反斜杠路径不放行() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        filter.doFilter(request("GET", "/api\\v1\\config"), resp, chain);
        assertEquals(401, resp.getStatus());
        assertEquals(false, chain.invoked);
    }

    /** 过滤器不应抛异常中断请求处理。 */
    @Test
    void 空URI不抛异常() {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "");
        req.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        RecordingChain chain = new RecordingChain();
        assertDoesNotThrow(() -> {
            try {
                filter.doFilter(req, resp, chain);
            } catch (ServletException | IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** 兜底：任何被拦截的响应都应是 JSON 包装，便于前端统一处理。 */
    @Test
    void 拦截响应为JSON包装() throws Exception {
        LocalAccessFilter filter = new LocalAccessFilter(propsWithToken("secret-token"));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(request("GET", "/api/v1/config"), resp, new RecordingChain());
        String body = resp.getContentAsString();
        assertEquals(true, body.startsWith("{"));
        assertEquals(true, body.contains("\"code\""));
    }
}
