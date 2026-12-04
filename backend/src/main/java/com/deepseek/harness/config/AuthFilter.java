package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 登录校验过滤器（业务层身份），与 {@link LocalAccessFilter}（部署层防线）分工明确：
 *
 * <ul>
 *   <li>{@link LocalAccessFilter}：解决「这个请求是不是来自被允许的部署入口」——
 *       令牌、Host/Origin 白名单。它挡的是 DNS Rebinding / CSRF / 裸奔到公网。
 *   <li>本过滤器：解决「这个请求代表谁、能不能用这个功能」——登录态与角色。
 * </ul>
 *
 * <p>顺序上本类排在 LocalAccessFilter <b>之后</b>：先确认请求来自可信入口，
 * 再谈身份，否则等于给外网留了一个「先认证再看门」的通道。
 *
 * <p><b>放行清单是白名单式</b>：只有登录接口与健康检查类路径豁免，其余一律要求登录。
 * 用白名单而不是「/api/v1/sessions 需要登录」这类黑名单，是因为后者每加一个接口
 * 都要记得补一条，漏掉就是裸奔；前者默认全部受保护，漏掉的后果是「多要一次登录」。
 *
 * <p><b>角色判定一律回库查</b>，不信任令牌里的内容：令牌只用来确定「你是谁」，
 * 「你是不是管理员」必须看当前数据库状态——否则管理员被降级后，他手里的旧令牌
 * 仍然能进后台，直到 7 天后过期。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter implements Filter {

    /** 登录令牌请求头。 */
    public static final String TOKEN_HEADER = "X-Auth-Token";

    /** 请求属性里存放当前用户 id 的 key（Controller 用 {@code @RequestAttribute} 取）。 */
    public static final String ATTR_USER_ID = "authUserId";

    /**
     * 查询参数形式的令牌名（仅下载类路径接受）。
     *
     * <p>只在 {@link #allowsTokenInQuery} 允许的路径上生效，其余接口仍只认请求头。
     */
    public static final String TOKEN_QUERY_PARAM = "access_token";

    /**
     * 允许从查询参数取令牌的路径后缀/前缀。
     *
     * <p>这些路径的共同点：<b>由浏览器直接发起</b>（顶层导航或 img src），
     * 前端无法给它们加自定义请求头。清单是白名单式——新增下载类接口必须显式登记，
     * 否则默认要求走请求头（宁可多改一行，也不要默默把所有接口的令牌暴露到 URL 里）。
     */
    private static final Set<String> TOKEN_IN_QUERY_PATHS = Set.of("/api/v1/files/export", "/api/v1/files/preview");

    /** 下载类路径的前缀匹配（带路径参数的，如 /sessions/{id}/export）。 */
    private static final Set<String> TOKEN_IN_QUERY_SUFFIX = Set.of(
            // 会话导出 /api/v1/sessions/{id}/export
            "/export",
            // 项目群产物下载 /api/v1/teams/{id}/artifacts/{aid}/download
            "/download");

    /**
     * 该路径是否接受「查询参数里的令牌」。
     *
     * <p>判断刻意保守：命中精确路径，或以 {@code /export}、{@code /download} 结尾。
     * 用结尾匹配是因为这些接口的 URL 都带 id 路径参数，无法逐一枚举。
     */
    private static boolean allowsTokenInQuery(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        if (TOKEN_IN_QUERY_PATHS.contains(path)) {
            return true;
        }
        for (String suffix : TOKEN_IN_QUERY_SUFFIX) {
            if (path.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 无需登录即可访问的路径（精确匹配）。 */
    private static final Set<String> PUBLIC_EXACT = Set.of(
            "/api/v1/auth/login",
            // 健康检查：容器 healthcheck 不能依赖登录态，否则探活永远失败
            "/api/v1/auth/health");

    private static final Set<String> PUBLIC_PREFIX = Set.of(
            // 忘记口令/重置走独立流程（当前版本未开放，留着位置避免将来加了却忘了放行）
            "/api/v1/auth/public");

    private final HarnessProperties props;
    private final TokenService tokenService;
    private final UserService userService;

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;

        // 预检直接放行（与 LocalAccessFilter 同理：预检不触达任何业务方法）
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            chain.doFilter(request, response);
            return;
        }

        String path = req.getRequestURI() == null ? "" : req.getRequestURI();
        // 只对 /api 生效：静态资源、前端路由、错误页都不归这里管
        if (!path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        if (isPublicPath(path)) {
            chain.doFilter(request, response);
            return;
        }
        // 登录校验可整体关闭（老部署升级过渡用，见 HarnessProperties.loginRequired）
        if (!props.isLoginRequired()) {
            chain.doFilter(request, response);
            return;
        }

        // 取令牌：优先请求头；取不到时，<b>仅对下载类路径</b>允许从查询参数读。
        //
        // 为什么要有查询参数这条路径：导出 ZIP / 产物下载 / 图片预览都是浏览器直接发起的
        // 顶层导航或 <img src>，无法附加自定义请求头，只认请求头就必然 401。
        //
        // 为什么限定路径而不是全接口放开：URL 会进访问日志、浏览器历史、Referer。
        // 长效令牌一旦出现在 URL 里就等于长期凭证泄露；这类路径上用的是
        // 前端临时申请的短时效令牌（见 TokenService#issueShortLived），
        // 窗口只有几十秒。其余接口仍严格要求走请求头。
        String token = req.getHeader(TOKEN_HEADER);
        if ((token == null || token.isBlank()) && allowsTokenInQuery(path)) {
            token = req.getParameter(TOKEN_QUERY_PARAM);
        }
        TokenService.Claims claims = tokenService.verify(token);
        if (claims == null) {
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "未登录或登录已过期，请重新登录");
            return;
        }
        SysUser user = userService.findById(claims.userId());
        if (user == null) {
            // 令牌签名有效但用户已被删除：按登录失效处理，而不是 500
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "账号不存在，请重新登录");
            return;
        }
        if (!user.isEnabled()) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, 403, "该账号已被停用，请联系管理员");
            return;
        }
        // 令牌版本校验：改密/重置口令后库里版本 +1，旧令牌（带老版本号）立刻对不上。
        // 这是「无状态令牌 + 强制下线」的实现方式，见 SysUser.tokenVersion 的说明。
        // 单独给一句提示，别让用户以为是系统抽风——他刚刚改过口令的话就说得通了。
        if (claims.tokenVersion() != user.tokenVersionOrZero()) {
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "口令已变更，请重新登录");
            return;
        }
        // 后台接口在登录之上再叠一层管理员校验：/api/v1/admin/** 一律要求 admin 角色。
        // 放在过滤器里而不是每个 Controller 各写一遍，是为了让「新增后台接口忘了加注解」
        // 不会变成越权入口。
        if (path.startsWith("/api/v1/admin/") && !user.isAdmin()) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, 403, "需要管理员权限");
            return;
        }

        req.setAttribute(ATTR_USER_ID, user.getId());
        chain.doFilter(request, response);
    }

    private boolean isPublicPath(String path) {
        if (PUBLIC_EXACT.contains(path)) {
            return true;
        }
        for (String prefix : PUBLIC_PREFIX) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 与 ApiResult 同构的错误响应，让前端能用同一套解析逻辑处理。 */
    private void writeJson(HttpServletResponse resp, int httpStatus, int code, String message) throws IOException {
        resp.setStatus(httpStatus);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"code\":" + code + ",\"message\":\"" + message + "\",\"data\":null}");
    }
}
