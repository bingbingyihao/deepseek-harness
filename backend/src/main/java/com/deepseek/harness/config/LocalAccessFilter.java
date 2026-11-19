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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * 本地访问控制过滤器（默认作用于<b>全部</b>请求，fail-closed）。
 *
 * <p>判定方向是「默认校验，仅豁免显式声明的路径前缀」而非「命中 /api 前缀才校验」：
 * 后者会被 URL 编码绕过——Tomcat 在路由阶段把 {@code %61pi} 解码为 {@code api} 并正常分发，
 * 过滤器若用未解码的 {@code getRequestURI()} 判前缀就会整体放行——这是一条真实存在过的
 * 提权通道：给路径加上编码即可跳过令牌、Host、Origin 三道防线，直接调用文件读写与命令执行接口。
 *
 * <ul>
 *   <li>令牌校验：{@code harness.auth-token}（HARNESS_TOKEN）配置后，请求必须携带等值
 *       {@code X-Harness-Token} 请求头，否则返回 401；留空则跳过（开发直连模式）。
 *   <li>Host 校验：仅当请求来自回环地址时生效（防 DNS Rebinding）——
 *       浏览器把攻击者域名解析到 127.0.0.1 时 Host 为攻击者域名，将因不在 {@code harness.allowed-hosts}
 *       白名单而被拒绝；反向代理等对外部署需显式把域名加入白名单。
 *   <li>Origin 校验（CSRF 补充防线）：同样仅对回环来源生效。浏览器跨站请求（含
 *       {@code multipart/form-data} 这类无需 CORS 预检的"简单请求"，如恶意网页向本机上传文件）
 *       都会携带 Origin，若不在 {@code harness.cors-allowed-origins} 白名单内则直接拒绝；
 *       未携带 Origin 的本机进程请求（curl / Node 客户端等）不受影响。令牌 + Host + Origin
 *       三道防线共同收敛回环暴露面。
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

        // CORS 预检交给 CorsConfig 处理：预检不携带自定义请求头，无法在此校验令牌；
        // 且预检不会触达任何 Controller 方法，放行不构成绕过。
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        // 判定方向：默认校验全部请求，仅对显式声明的豁免路径放行（fail-closed）。
        //
        // 此前是「用 getRequestURI() 判断是否 /api/ 前缀，命中才校验」，而 Tomcat 在路由阶段
        // 会解码 %61 这类转义：过滤器看到 /%61pi/v1/... 判定为非 /api 而整体放行，
        // 控制器却按解码后的 /api/v1/... 正常路由，导致 Token/Host/Origin 三道防线同时被跳过。
        // 现改为不依赖「路径长什么样」来决定是否设防，从根上消除该绕过。
        if (isExemptPath(normalizedPath(req))) {
            chain.doFilter(request, response);
            return;
        }
        // 1) Host 白名单（仅回环来源，防 DNS Rebinding）
        if (isLoopback(req.getRemoteAddr()) && !hostAllowed(req)) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, "非法的 Host 请求头，已拒绝本次本地访问");
            return;
        }
        // 2) Origin 白名单（仅回环来源，防跨站表单/上传等无预检请求的 CSRF）
        if (isLoopback(req.getRemoteAddr()) && !originAllowed(req)) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, "非法的 Origin 来源，已拒绝本次跨站请求");
            return;
        }
        // 3) 可选访问令牌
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

    /**
     * 归一化后的请求路径：解码百分号转义、统一反斜杠，使其与 Tomcat 路由所用路径一致。
     *
     * <p>仅用于豁免路径判定。解码失败（非法转义）时原样返回，从而不匹配任何豁免项、
     * 走完整校验（宁可多校验，不可漏校验）。
     */
    private String normalizedPath(HttpServletRequest req) {
        String raw = req.getRequestURI();
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String decoded;
        try {
            decoded = UriUtils.decode(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return raw;
        }
        return normalizeSegments(decoded.replace('\\', '/'));
    }

    /**
     * 归一化路径中的 {@code .} 与 {@code ..} 段，与 Tomcat 路由前的路径处理保持一致。
     *
     * <p>必要性：若豁免判定只看字符串前缀，{@code /public/../api/v1/config} 会因以豁免前缀开头
     * 而被放行，但 Tomcat 会把它归一化为 {@code /api/v1/config} 交给高权限控制器——豁免范围被意外扩大。
     * 含越界 {@code ..}（溢出到根之上）时返回原值，从而不匹配任何豁免项、走完整校验。
     */
    private static String normalizeSegments(String path) {
        if (path.indexOf('.') < 0) {
            return path;
        }
        List<String> out = new ArrayList<>();
        boolean trailingSlash = path.endsWith("/");
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (out.isEmpty()) {
                    // 溢出到根之上：无法安全归一化，交由完整校验处理
                    return path;
                }
                out.remove(out.size() - 1);
                continue;
            }
            out.add(segment);
        }
        return "/" + String.join("/", out) + (trailingSlash && !out.isEmpty() ? "/" : "");
    }
    /**
     * 是否为配置声明的豁免路径（前缀匹配；列表默认为空，即所有请求都校验）。
     *
     * <p>入参须是 {@link #normalizedPath} 归一化后的路径，避免「编码或 {@code ..} 变形绕过豁免判定」。
     */
    private boolean isExemptPath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        for (String prefix : props.getAuthExemptPaths()) {
            if (prefix != null && !prefix.isBlank() && path.startsWith(prefix.trim())) {
                return true;
            }
        }
        return false;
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

    /** Origin 请求头是否在白名单内（harness.cors-allowed-origins，精确匹配）。
     * 未携带 Origin（curl / Node 等本机进程）视为通过。 */
    private boolean originAllowed(HttpServletRequest req) {
        String origin = req.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return true;
        }
        String normalized = origin.trim().toLowerCase(Locale.ROOT);
        for (String allowed : props.getCorsAllowedOrigins()) {
            if (allowed != null && allowed.trim().toLowerCase(Locale.ROOT).equals(normalized)) {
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
