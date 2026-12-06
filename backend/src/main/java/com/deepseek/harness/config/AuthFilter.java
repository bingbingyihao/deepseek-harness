package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.RequestPaths;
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
 *
 * <h2>关于路径判定（这里踩过一次真实的洞）</h2>
 *
 * <p>本类曾经用 <b>未解码</b> 的 {@code request.getRequestURI()} 判断「是不是 /api 请求」，
 * 且判定方向是「不像 /api 就直接放行」。而 Tomcat 在路由阶段会把 {@code /%61pi/v1/...}
 * 解码成 {@code /api/v1/...}、把 {@code /api;x/v1/...} 的 matrix 参数剥掉，
 * 然后正常分发到 Controller。结果是：**给 URL 加一点变形就能跳过整个登录校验**，
 * 实测可未登录读取全部会话、后台账号列表、服务器清单与任意目录的文件列表。
 *
 * <p>现在的做法有两条硬约束，改动时不要退化：
 *
 * <ol>
 *   <li><b>路径必须先归一化</b>：统一走 {@link RequestPaths#normalize}，
 *       与 {@link LocalAccessFilter} 用同一份实现（同一条规则只留一份实现）。
 *   <li><b>判定方向必须是 fail-closed</b>：默认要求登录，只有显式白名单才豁免。
 *       不依赖「路径长得像不像 API」来决定是否设防。
 * </ol>
 *
 * <p>此外 {@code /api/v1/admin/**} 的角色校验<b>提到登录开关之前</b>：
 * {@code loginRequired=false} 只是「老部署升级过渡时先不校验登录态」，
 * 不能顺带把后台开出去（与文档承诺一致）。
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
     * 请求属性里存放当前会话 id 的 key。
     *
     * <p>登出、下载令牌签发这类需要「针对本次登录」的操作要用它——
     * 只有 userId 是不够的：一个用户可能同时在多台设备登录。
     */
    public static final String ATTR_SESSION_ID = "authSessionId";

    /** 后台接口的统一前缀。 */
    public static final String ADMIN_PREFIX = "/api/v1/admin/";

    /**
     * 查询参数形式的令牌名（仅下载类路径接受）。
     *
     * <p>只在 {@link #allowsTokenInQuery} 允许的路径上生效，其余接口仍只认请求头。
     */
    public static final String TOKEN_QUERY_PARAM = "access_token";

    /**
     * 允许从查询参数取令牌的路径（精确匹配）。
     *
     * <p>这些路径的共同点：<b>由浏览器直接发起</b>（顶层导航或 img src），
     * 前端无法给它们加自定义请求头。清单是白名单式——新增下载类接口必须显式登记，
     * 否则默认要求走请求头（宁可多改一行，也不要默默把所有接口的令牌暴露到 URL 里）。
     */
    private static final Set<String> TOKEN_IN_QUERY_PATHS = Set.of("/api/v1/files/export", "/api/v1/files/preview");

    /** 下载类路径的后缀匹配（带路径参数的，如 /sessions/{id}/export）。 */
    private static final Set<String> TOKEN_IN_QUERY_SUFFIX = Set.of(
            // 会话导出 /api/v1/sessions/{id}/export
            "/export",
            // 项目群产物下载 /api/v1/teams/{id}/artifacts/{aid}/download
            "/download");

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
    /** 会话存储：验签之后用它确认「这次登录是否仍然有效」（登出/被吊销后查不到）。 */
    private final com.deepseek.harness.business.session.SessionStore sessionStore;

    /**
     * 该路径是否属于「免登录」白名单。
     *
     * <p><b>入参必须是 {@link RequestPaths#normalize} 归一化后的路径</b>：
     * 传原始 URI 会让 {@code /%61pi/v1/auth/login/../me} 之类的变形骗过白名单判定。
     * 暴露为 public static 是给 {@code AuthGuardInterceptor} 复用，避免两处各写一份。
     */
    public static boolean isPublicPath(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return false;
        }
        if (PUBLIC_EXACT.contains(normalizedPath)) {
            return true;
        }
        for (String prefix : PUBLIC_PREFIX) {
            if (normalizedPath.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该路径是否接受「查询参数里的令牌」。
     *
     * <p>判断刻意保守：命中精确路径，或以 {@code /export}、{@code /download} 结尾。
     * 用结尾匹配是因为这些接口的 URL 都带 id 路径参数，无法逐一枚举。
     *
     * <p>入参同样是归一化后的路径。
     */
    public static boolean allowsTokenInQuery(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return false;
        }
        if (TOKEN_IN_QUERY_PATHS.contains(normalizedPath)) {
            return true;
        }
        for (String suffix : TOKEN_IN_QUERY_SUFFIX) {
            if (normalizedPath.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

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

        // 归一化：解码 %61、剥掉 ;matrix 参数、归一化 . 与 ..，与 Tomcat 路由用的路径一致。
        // 这里是本类最关键的一行——去掉它，/ %61pi 之类的变形会让整个登录校验失效。
        String path = RequestPaths.normalize(req.getRequestURI());

        // 只对 /api 生效：静态资源、前端路由、错误页（/error 转发）都不归这里管。
        // 因为 path 已归一化，/%61pi/... 与 /api;x/... 在这一步之前就已经被识别为 /api/...。
        if (!path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        if (isPublicPath(path)) {
            chain.doFilter(request, response);
            return;
        }

        // 取令牌：优先请求头；取不到时，仅对下载类 GET 路径允许从查询参数读。
        //
        // 为什么要有查询参数这条路径：导出 ZIP / 产物下载 / 图片预览都是浏览器直接发起的
        // 顶层导航或 <img src>，无法附加自定义请求头，只认请求头就必然 401。
        //
        // 为什么限定路径 + 限定 GET：URL 会进访问日志、浏览器历史、Referer。
        // 用一个 <img src> 就能触发的请求绝不能是写操作，否则等于开了 CSRF 通道。
        String token = req.getHeader(TOKEN_HEADER);
        if ((token == null || token.isBlank()) && "GET".equalsIgnoreCase(req.getMethod()) && allowsTokenInQuery(path)) {
            token = req.getParameter(TOKEN_QUERY_PARAM);
        }

        // 登录校验可整体关闭（老部署升级过渡用，见 HarnessProperties.loginRequired）。
        //
        // 但它<b>不等于「后台免登录」</b>：/api/v1/admin/** 在任何情况下都要求 admin 角色。
        // 所以这个分支是「不要求登录态，但带了有效令牌仍然认出身份」——
        // 没带令牌（或令牌无效）访问后台一律 403，而不是放行。
        if (!props.isLoginRequired()) {
            SysUser optional = userOf(tokenService.verify(token));
            if (path.startsWith(ADMIN_PREFIX) && (optional == null || !optional.isAdmin())) {
                writeJson(resp, HttpServletResponse.SC_FORBIDDEN, 403, "后台接口需要管理员身份");
                return;
            }
            if (optional != null) {
                req.setAttribute(ATTR_USER_ID, optional.getId());
            }
            chain.doFilter(request, response);
            return;
        }

        TokenService.Claims claims = tokenService.verify(token);
        if (claims == null) {
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "未登录或登录已过期，请重新登录");
            return;
        }
        // 下载专用令牌只能用于下载类路径。
        // 它会被拼进 URL，必然进入访问日志/浏览器历史/Referer——若不限作用域，
        // 这枚「为下载而生」的令牌就成了 60 秒有效的通用令牌。
        if (claims.isDownloadOnly() && !allowsTokenInQuery(path)) {
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "该令牌仅限下载使用，请重新登录");
            return;
        }
        // ---- 第二道：会话是否仍然有效（Redis） ----
        //
        // 验签通过只说明「这枚令牌是我签的、还没过期」，并不说明「这次登录仍然有效」。
        // 登出、被管理员强制下线、改密都会删掉 Redis 里的会话，此时令牌应当立即作废。
        //
        // 注意这三种结果是不同的，绝不能混为一谈：
        //   · 会话存在           → 通过
        //   · 会话确认不存在     → 401（用户会看到「请重新登录」，这是对的）
        //   · Redis 查询失败     → 503（服务不可用，前端不清登录态）
        //
        // 把「查不到」当成「不存在」是本分支最危险的写法：Redis 抖动几秒就会让
        // 全员被踢回登录页，而他们的令牌其实是好的。
        SessionOutcome outcome = resolveSession(claims);
        if (outcome.isStoreDown()) {
            writeJson(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, 503, "会话服务暂时不可用，请稍后重试（你的登录状态未失效）");
            return;
        }
        if (outcome.session() == null) {
            writeJson(resp, HttpServletResponse.SC_UNAUTHORIZED, 401, "登录已失效，请重新登录");
            return;
        }

        SysUser user = userOf(claims);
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
        // 不会变成越权入口（AdminUserController 的注释就是这么承诺的）。
        if (path.startsWith(ADMIN_PREFIX) && !user.isAdmin()) {
            writeJson(resp, HttpServletResponse.SC_FORBIDDEN, 403, "需要管理员权限");
            return;
        }

        // 活跃即续期：只在剩余 TTL 低于阈值时真正写 Redis（见 SessionStore#touch）。
        //
        // 两个前提不能漏：
        //   1) 只在「会话校验开启」时续期——回滚模式（required=false）下根本没有会话可续，
        //      此时还去写 Redis 会让回滚手段本身依赖 Redis，等于没回滚；
        //   2) 续期是「尽力而为」：失败不影响本次请求（会话此刻仍然有效），
        //      实现里已吞掉异常，绝不能让续期失败把正常请求变成 500。
        if (props.getSession().isRequired()) {
            sessionStore.touch(
                    claims.sid(), tokenService.ttlMillis(), props.getSession().getRenewThreshold());
        }

        req.setAttribute(ATTR_USER_ID, user.getId());
        req.setAttribute(ATTR_SESSION_ID, claims.sid());
        chain.doFilter(request, response);
    }

    /**
     * 查询会话，并把「不存在」与「查不到」区分开。
     *
     * <p>{@code required=false} 时退化为纯签名校验（回滚开关，见
     * {@code harness.session.required}）。此时返回一个占位结果，
     * 让上层逻辑不必到处判空——session id 缺失只影响登出与下载令牌，不影响鉴权。
     */
    private SessionOutcome resolveSession(TokenService.Claims claims) {
        if (!props.getSession().isRequired()) {
            return SessionOutcome.passed(new com.deepseek.harness.business.session.SessionRecord(
                    claims.sid(), claims.userId(), null, claims.tokenVersion(), 0L, 0L));
        }
        if (claims.isLegacyWithoutSession()) {
            // 升级前签发的老令牌：没有 sid，Redis 里必然没有会话。
            // 按「不存在」处理（401），让用户重新登录一次——这是本分支唯一的一次性代价。
            log.debug("拒绝无会话 id 的历史令牌（userId={}），请重新登录", claims.userId());
            return SessionOutcome.absent();
        }
        try {
            var session = sessionStore.find(claims.sid());
            return session == null ? SessionOutcome.absent() : SessionOutcome.passed(session);
        } catch (com.deepseek.harness.business.session.SessionStore.SessionStoreUnavailableException e) {
            log.error("[会话] 校验会话失败，本次请求按服务不可用处理（503）: {}", e.getMessage());
            return SessionOutcome.unavailable();
        }
    }

    /**
     * 会话查询的三态结果。
     *
     * <p>用普通类而不是 record：组件名 {@code unavailable} 会与静态工厂方法
     * {@code unavailable()} 生成同名访问器，编译期就会冲突。
     */
    private static final class SessionOutcome {

        private final com.deepseek.harness.business.session.SessionRecord session;

        private final boolean storeDown;

        private SessionOutcome(com.deepseek.harness.business.session.SessionRecord session, boolean storeDown) {
            this.session = session;
            this.storeDown = storeDown;
        }

        static SessionOutcome passed(com.deepseek.harness.business.session.SessionRecord session) {
            return new SessionOutcome(session, false);
        }

        static SessionOutcome absent() {
            return new SessionOutcome(null, false);
        }

        /** 存储不可用（区别于「会话不存在」，调用方必须返回 503）。 */
        static SessionOutcome unavailable() {
            return new SessionOutcome(null, true);
        }

        com.deepseek.harness.business.session.SessionRecord session() {
            return session;
        }

        boolean isStoreDown() {
            return storeDown;
        }
    }

    /** 由令牌载荷取出用户（令牌无效或用户已删除时返回 {@code null}，不抛异常）。 */
    private SysUser userOf(TokenService.Claims claims) {
        return claims == null ? null : userService.findById(claims.userId());
    }

    /** 与 ApiResult 同构的错误响应，让前端能用同一套解析逻辑处理。 */
    private void writeJson(HttpServletResponse resp, int httpStatus, int code, String message) throws IOException {
        resp.setStatus(httpStatus);
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write("{\"code\":" + code + ",\"message\":\"" + message + "\",\"data\":null}");
    }
}
