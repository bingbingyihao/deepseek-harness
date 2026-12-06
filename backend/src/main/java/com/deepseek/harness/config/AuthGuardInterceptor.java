package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.RequestPaths;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 登录守卫拦截器：兜住「请求已经进到 Controller，却没有人被认出来」的情况。
 *
 * <p><b>为什么在 {@link AuthFilter} 之外还要这一道</b>：
 * 现在全部业务 Controller 用的是
 * {@code @RequestAttribute(name = ATTR_USER_ID, required = false) Long userId}，
 * 而 {@code SessionService#require(Long ownerId, Long id)} 把 {@code ownerId == null}
 * 定义成「不过滤（内部链路用）」。这两个设计各自都合理，合起来却是一条隐形的越权通道：
 *
 * <ul>
 *   <li>只要上游有什么原因没设置 {@code authUserId}（过滤器漏写、将来换个实现、
 *       某条路径被意外豁免），Controller 拿到的就是 {@code null}；</li>
 *   <li>于是归属校验被跳过，请求以「内部链路」的身份读到了别人的数据；</li>
 *   <li>而且<b>不会报错、不会打日志</b>，肉眼测试完全正常。</li>
 * </ul>
 *
 * <p>这正是本次事故的二阶影响：{@code /%61pi/...} 绕过 {@link AuthFilter} 之后，
 * 不只是「能进门」，而是「能看所有人所有会话」。
 *
 * <p>本拦截器把这件事从<b>静默越权</b>变成<b>明确 401</b>：到了业务层却没有人，
 * 一律当未登录处理。它不替代 {@link AuthFilter}，是它的最后一道保险。
 *
 * <p><b>为什么不直接把那 19 处注解改成 {@code required = true}</b>：
 * 那样「登录校验关闭（过渡模式）」时这些接口会全部报参数解析异常，
 * 破坏 {@code harness.login-required=false} 的过渡能力；而且注解抛的是 Spring 内部异常，
 * 文案对用户不友好。拦截器能给出与登录流程一致的 401 JSON。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthGuardInterceptor implements HandlerInterceptor {

    private final HarnessProperties props;

    /**
     * 只在 {@code preHandle} 判定，不碰响应体内容。
     *
     * @return {@code true} 继续交给 Controller；{@code false} 已写出 401
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        // 过渡模式：不要求登录态，身份可为空（与 AuthFilter 的判定保持一致）
        if (!props.isLoginRequired()) {
            return true;
        }
        String path = RequestPaths.normalize(request.getRequestURI());
        if (AuthFilter.isPublicPath(path)) {
            return true;
        }
        if (request.getAttribute(AuthFilter.ATTR_USER_ID) != null) {
            return true;
        }
        // 走到这里说明「业务接口被调用了，但上游没有认出任何人」。
        // 记一条 warn：这种情况正常永远不该发生，出现即意味着过滤器链路有缺口。
        log.warn("鉴权守卫拦截：路径 {} 已进入业务层但没有登录身份（上游过滤器可能未设置 {}）", path, AuthFilter.ATTR_USER_ID);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":401,\"message\":\"未登录或登录已过期，请重新登录\",\"data\":null}");
        return false;
    }
}
