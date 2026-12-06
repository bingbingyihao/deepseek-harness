package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.DispatcherType;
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
 * <p>按「请求速率」限流当前有两类：<ul>
 *   <li>{@code chat:running}：生成任务并发数（进 SSE 前占位，任务结束释放）；</li>
 *   <li>{@code sse:conn}：SSE 长连接数（进流占位，关闭回调释放）。</li>
 * </ul>
 *
 * <p><b>为什么这两条都选「并发计数」而不是「速率」</b>：
 * 一条消息可能让 agent 跑几分钟，正常用户不会中途再发，用速率限会误伤；
 * 而 SSE 是常驻连接，本来就没有「频率」可言——真正的风险是「连接数」。
 *
 * <h2>名额的「占一次、减一次」保障（这里修过一个导致永久限流的缺陷）</h2>
 *
 * <p>占位发生在 {@code preHandle}，但<b>两处都必须收紧</b>，否则名额会静默泄漏：
 *
 * <ol>
 *   <li><b>只认 {@link DispatcherType#REQUEST}。</b>
 *       SSE 用的是 Servlet 异步模型：REQUEST 派发进 Controller 拿到 {@code SseEmitter} 后开启异步，
 *       流结束时容器再以 ASYNC 派发一次收尾，而 Spring MVC 在这两次派发中都会调用
 *       {@code preHandle}。不判定派发类型的话，一次对话会占 2 个名额；而 emitter 的关闭回调
 *       只减 1 个，于是每聊一轮就净泄漏 1 个名额，累计到上限后
 *       <b>哪怕会话全删干净、也没有任何任务在跑</b>，新对话依旧报「同时进行的任务过多」。</li>
 *   <li><b>{@code afterCompletion} 必须兜底释放。</b>
 *       占位成功之后、把名额交给 emitter 之前，有几条路径会直接抛异常：
 *       {@code sessionService.require} 的 404/403、同会话并发的 409、全局许可的 429。
 *       它们既不会产生 emitter，也就不会触发任何关闭回调。没有兜底时每失败一次
 *       就永久吃掉一个名额——现象与上一条完全一样，所以两条必须一起修。</li>
 * </ol>
 *
 * <p>兜底与 emitter 回调可能同时触发，因此释放统一走
 * {@link ChatConcurrencyGuard.Lease#releaseOnce()}（幂等）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimiter limiter;
    private final HarnessProperties props;
    private final ChatConcurrencyGuard chatConcurrencyGuard;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!props.getRateLimit().isEnabled()) {
            return true;
        }
        // 只有「客户端真正发起的这一次」才占名额。
        //
        // ASYNC 是 SSE 流结束时容器补的一次收尾派发，它不代表新任务；
        // 若在这里也占位，一次对话会占掉两个名额却只释放一个 —— 详见类注释第 1 条。
        if (request.getDispatcherType() != DispatcherType.REQUEST) {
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
            // 正常路径由 Controller 注册到 emitter 的关闭回调；异常路径由 afterCompletion 兜底。
            // 两者共用同一个租约，因此不会重复 DECR。
            ChatConcurrencyGuard.Lease lease = chatConcurrencyGuard.newLease(userId, true);
            request.setAttribute(SSE_SLOT_LEASE, lease);
            request.setAttribute(SSE_SLOT_ACQUIRED, Boolean.TRUE);
            return true;
        }

        if (isChatStartPath(path) && "POST".equalsIgnoreCase(request.getMethod())) {
            if (!limiter.acquireSlot(RateLimitRules.CHAT_CONCURRENT, userKey)) {
                log.info("用户 {} 的并发生成任务已达上限（{}），拒绝新任务: {}", userId, RateLimitRules.CHAT_CONCURRENT.capacity(), path);
                reject(response, RateLimitRules.CHAT_CONCURRENT, "同时进行的任务过多，请等待当前任务结束或先停止其中一个");
                return false;
            }
            ChatConcurrencyGuard.Lease lease = chatConcurrencyGuard.newLease(userId, false);
            request.setAttribute(CHAT_SLOT_LEASE, lease);
            request.setAttribute(CHAT_SLOT_ACQUIRED, Boolean.TRUE);
            return true;
        }
        return true;
    }

    /**
     * 请求收尾兜底：把本次请求占用的名额还回去。
     *
     * <p>为什么必须有这一步：名额是在 {@code preHandle} 占的，而「把名额交给 emitter 的关闭回调」
     * 是 Controller 才做的事。中间任何一步抛异常（404/403/409/429）都不会产生 emitter，
     * 于是关闭回调永远不会注册、名额永远不会归还。这类泄漏不会自愈，
     * 用户看到的正是「会话都删了、任务早结束了，还是提示最多 3 个并发」。
     *
     * <p>对真正进入 SSE 的长连接，{@code afterCompletion} 在异步开启时就已触发
     * （此时任务仍在跑），所以<b>不能</b>在这里无条件释放——否则长连接还没结束、
     * 名额就已经还回去了，等于把限额放宽成「同时能开无限个」。
     * 判断依据是 Controller 是否调过 {@link #markHandedOver}：调过就说明名额已交给
     * emitter 的关闭回调，这里跳过；没调过（异常路径）则说明没人会释放，这里兜底。
     */
    @Override
    public void afterCompletion(
            HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        ChatConcurrencyGuard.Lease lease = leaseOf(request);
        if (lease == null) {
            return;
        }
        if (isHandedOver(request)) {
            // 已交给 emitter 的关闭回调：由它在那条连接真正结束时释放。
            // 这里绝不能减，否则长连接还在跑就把名额还了。
            return;
        }
        lease.releaseOnce();
    }

    /** 请求属性：本请求是否占用了 SSE 名额（供 Controller 决定要不要注册释放回调）。 */
    public static final String SSE_SLOT_ACQUIRED = "rateLimit.sseSlotAcquired";

    /** 请求属性：本请求是否占用了并发生成名额。 */
    public static final String CHAT_SLOT_ACQUIRED = "rateLimit.chatSlotAcquired";

    /** 请求属性：SSE 名额租约（幂等释放凭据）。 */
    public static final String SSE_SLOT_LEASE = "rateLimit.sseSlotLease";

    /** 请求属性：并发生成名额租约。 */
    public static final String CHAT_SLOT_LEASE = "rateLimit.chatSlotLease";

    /** 请求属性：名额已被 Controller 接管（交由 emitter 关闭回调释放）。 */
    private static final String SLOT_HANDED_OVER = "rateLimit.slotHandedOver";

    /**
     * 标记「本次请求占用的名额已交给 emitter 的关闭回调」。
     *
     * <p>Controller 在成功拿到 emitter 并注册完回调之后必须调用一次；
     * 不调用会让 {@code afterCompletion} 提前归还名额（限额被放宽），
     * 调用两次无副作用。
     */
    public static void markHandedOver(HttpServletRequest request) {
        if (request != null) {
            request.setAttribute(SLOT_HANDED_OVER, Boolean.TRUE);
        }
    }

    /** 取出本次请求对应的租约（没有占用时返回 {@code null}）。 */
    private static ChatConcurrencyGuard.Lease leaseOf(HttpServletRequest request) {
        Object lease = request.getAttribute(CHAT_SLOT_LEASE);
        if (lease == null) {
            lease = request.getAttribute(SSE_SLOT_LEASE);
        }
        return lease instanceof ChatConcurrencyGuard.Lease l ? l : null;
    }

    private static boolean isHandedOver(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(SLOT_HANDED_OVER));
    }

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
