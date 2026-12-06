package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 限流拦截器：按路径匹配规则，对「已登录用户」施加并发/连接数限制。
 *
 * <p><b>为什么放在拦截器而不是 Filter</b>：它需要 {@link AuthFilter#ATTR_USER_ID}——
 * 也就是必须<b>先认出是谁</b>，才能按用户维度限流。放在 Filter 里就只能按 IP 限，
 * 而 IP 在 NAT 与公司网络下是共享的，会大量误伤。
 *
 * <p>注册顺序见 {@code WebMvcConfig}：{@code AuthGuardInterceptor} 在前，
 * 本类在后。顺序反了的话，未登录请求会先被限流计数，把桶消耗在「本来就要 401」的请求上。
 *
 * <h2>本类只处理「并发/连接数」类规则</h2>
 *
 * <p>按「失败次数」限流的两条（登录、改密）不在这里——它们需要知道「认证结果是成功还是失败」，
 * 拦截器拿不到这个信息。那两条由 {@link LoginAttemptGuard} 在 Controller 内处理。
 *
 * <p>按「请求速率」限流当前<ul>
 *   <li>{@code chat:running}：生成任务并发数（进 SSE 前占位，任务结束释放）；</li>
 *   <li>{@code sse:conn}：SSE 长连接数（进流占位，关闭回调释放）。</li>
 * </ul>
 *
 * <p><b>为什么这两条都选「并发计数」而不是「速率」</b>：
 * 一条消息可能让 agent 跑几分钟，正常用户不会中途再发，用速率限会误伤；
 * 而 SSE 是常驻连接，本来就没有「频率」可言——真正的风险是「连接数」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimiter limiter;
    private final HarnessProperties props;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!props.getRateLimit().isEnabled()) {
            return true;
        }
        // 预检不触达业务方法，不计入
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        Object userIdAttr = request.getAttribute(AuthFilter.ATTR_USER_ID);
        if (!(userIdAttr instanceof Long userId)) {
            // 没有身份：交给 AuthGuardInterceptor 处理（它会返回 401）。
            // 这里不拦，也不计数——计数只会把桶消耗在注定失败的请求上。
            return true;
        }
        String path = request.getRequestURI() == null
                ? ""
                : com.deepseek.harness.common.RequestPaths.normalize(request.getRequestURI());
        String userKey = String.valueOf(userId);

        if (isSsePath(path) && "GET".equalsIgnoreCase(request.getMethod())) {
            if (!limiter.acquireSlot(RateLimitRules.SSE_CONNECTIONS, userKey)) {
                log.info("用户 {} 的 SSE 连接数已达上限（{}），拒绝新建连接: {}", userId, RateLimitRules.SSE_CONNECTIONS.capacity(), path);
                reject(response, RateLimitRules.SSE_CONNECTIONS, "同时打开的事件流过多，请关闭部分页面后重试");
                return false;
            }
            // 名额已占用 → 必须保证释放。
            // SSE 的释放由 Controller 侧的关闭回调负责（handler 拿不到 emitter），
            // 这里用请求属性打标记，避免 Controller 重复判断。
            request.setAttribute(SSE_SLOT_ACQUIRED, Boolean.TRUE);
            return true;
        }

        if (isChatStartPath(path) && "POST".equalsIgnoreCase(request.getMethod())) {
            if (!limiter.acquireSlot(RateLimitRules.CHAT_CONCURRENT, userKey)) {
                log.info("用户 {} 的并发生成任务已达上限（{}），拒绝新任务: {}", userId, RateLimitRules.CHAT_CONCURRENT.capacity(), path);
                reject(response, RateLimitRules.CHAT_CONCURRENT, "同时进行的任务过多，请等待当前任务结束或先停止其中一个");
                return false;
            }
            request.setAttribute(CHAT_SLOT_ACQUIRED, Boolean.TRUE);
            return true;
        }
        return true;
    }

    /** 请求属性：本请求是否占用了 SSE 名额（供 Controller 决定要不要注册释放回调）。 */
    public static final String SSE_SLOT_ACQUIRED = "rateLimit.sseSlotAcquired";

    /** 请求属性：本请求是否占用了并发生成名额。 */
    public static final String CHAT_SLOT_ACQUIRED = "rateLimit.chatSlotAcquired";

    /**
     * SSE 路径判定。
     *
     * <p>三条常驻连接：会话续播、单群事件流、全局群事件流。
     * 用「endsWith」而不是正则：路径都带 id 参数，无法枚举全量。
     */
    static boolean isSsePath(String path) {
        return path.endsWith("/messages/resume") || path.endsWith("/events") || path.endsWith("/events/all");
    }

    /**
     * 会开启一轮生成任务的路径。
     *
     * <p>只认 {@code POST /sessions/{id}/messages}：
     * {@code /messages/resume} 是续播已有任务，不新开一轮，不该占用并发名额。
     */
    static boolean isChatStartPath(String path) {
        if (!path.endsWith("/messages")) {
            return false;
        }
        // 排除 /messages/xxx 这类子路径（stop、supplement、tool-decisions 等）
        return path.startsWith("/api/v1/sessions/");
    }

    /** 写出 429 + 标准限流响应头。 */
    private void reject(HttpServletResponse response, RateLimitRule rule, String message) throws IOException {
        response.setStatus(429);
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Retry-After", String.valueOf(Math.max(1, rule.windowSeconds() / rule.capacity())));
        response.setHeader("X-RateLimit-Limit", String.valueOf(rule.capacity()));
        response.setHeader("X-RateLimit-Remaining", "0");
        response.getWriter().write("{\"code\":429,\"message\":\"" + message + "\",\"data\":null}");
    }
}
