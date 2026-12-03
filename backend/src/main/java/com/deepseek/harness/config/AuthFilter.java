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

    /** 无需登录即可访问的路径（精确匹配或前缀匹配见 {@link #isPublicPath}）。 */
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

        TokenService.Claims claims = tokenService.verify(req.getHeader(TOKEN_HEADER));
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
