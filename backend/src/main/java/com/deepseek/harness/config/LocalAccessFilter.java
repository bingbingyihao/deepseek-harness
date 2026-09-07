package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 本地访问控制过滤器（作用于全部 /api 接口）。
 *
 * <ul>
 *   <li>令牌校验：{@code harness.auth-token}（HARNESS_TOKEN）配置后，请求必须携带等值
 *       {@code X-Harness-Token} 请求头，否则返回 401；留空则跳过（开发直连模式）。
 *   <li>Host 校验：仅当请求来自回环地址时生效（防 DNS Rebinding）——
 *       浏览器把攻击者域名解析到 127.0.0.1 时 Host 为攻击者域名，将因不在 {@code harness.allowed-hosts}
 *       白名单而被拒绝；反向代理等对外部署需显式把域名加入白名单。
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalAccessFilter implements Filter {

    private static final String TOKEN_HEADER = "X-Harness-Token";

    private final HarnessProperties props;

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;

        String path = req.getRequestURI();
        if (path == null || !path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        // CORS 预检请求交给 CorsConfig 处理，不做本地校验
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        // 1) Host 白名单（仅回环来源，防 DNS Rebinding）
        if (isLoopback(req.getRemoteAddr()) && !hostAllowed(req)) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, "非法的 Host 请求头，已拒绝本次本地访问");
            return;
        }
        // 2) 可选访问令牌
        String token = props.getAuthToken();
        if (token != null && !token.isBlank()) {
            String given = req.getHeader(TOKEN_HEADER);
            byte[] expected = token.getBytes(StandardCharsets.UTF_8);
            byte[] actual = (given == null ? "" : given).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(expected, actual)) {
                writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, "未授权的本地访问（缺少或错误的访问令牌）");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** 请求方是否为回环地址（127.0.0.1 / ::1）。 */
    private boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null) {
            return false;
        }
        return "127.0.0.1".equals(remoteAddr) || "0:0:0:0:0:0:0:1".equals(remoteAddr) || "::1".equals(remoteAddr);
    }

    /** Host 请求头去掉端口/括号后是否在白名单内（localhost / 127.0.0.1 / ::1 等）。 */
    private boolean hostAllowed(HttpServletRequest req) {
        String host = req.getHeader("Host");
        if (host == null || host.isBlank()) {
            return false;
        }
        String name;
        String trimmed = host.trim();
        if (trimmed.startsWith("[")) {
            // IPv6 字面量：[::1]:8080
            int end = trimmed.indexOf(']');
            if (end < 0) {
                return false;
            }
            name = trimmed.substring(1, end);
        } else {
            name = trimmed.split(":")[0];
        }
        name = name.toLowerCase(Locale.ROOT);
        while (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }
        for (String allowed : props.getAllowedHosts()) {
            if (allowed != null && allowed.trim().toLowerCase(Locale.ROOT).equals(name)) {
                return true;
            }
        }
        return false;
    }

    private void writeJson(HttpServletResponse resp, int status, String message) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"code\":" + status + ",\"message\":\"" + escapeJson(message) + "\",\"data\":null}");
    }

    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
