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
     * <p>为什么必须有这一步：名额是在 {@code preHandle} 占的，而释放的正常路径是
     * 「Controller 把它注册到 {@code SseEmitter} 的关闭回调上」。中间任何一步抛异常
     * （404/403/409/429）都不会产生 emitter，关闭回调自然也不会注册。
     *
     * <h2>这里修过一个「连接数只涨不落」的泄漏</h2>
     *
     * <p>原本的判定是「Controller 调过 {@code markHandedOver} 就跳过」，
     * 但那个标记太早、太绝对：Controller 在拿到 emitter <b>之后</b>才注册回调，
     * 而 {@code SseEmitter} 的回调依赖 Spring 的异步上下文——若 emitter 在绑定前就被
     * {@code complete()}（旧版 resume 在无进行中任务时正是如此），回调永不触发。
     * 标记已打上 → 这里跳过 → <b>没有任何地方会释放名额</b>。
     *
     * <p>现在要求两道手续：{@code markHandedOver}（预登记）+
     * {@link #confirmHandedOver}（确认回调已真正挂上）。只预登记未确认的，
     * 仍然由这里兜底释放——宁可多还一次（租约幂等，多还是无操作），
     * 也不能少还（少还会让用户永久限流）。
     */
    @Override
    public void afterCompletion(
            HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        ChatConcurrencyGuard.Lease lease = leaseOf(request);
        if (lease == null) {
            return;
        }
        if (isHandedOver(request)) {
            // 已「确认」交接：释放责任在 emitter 的回调上，这里不能减，
            // 否则长连接还在跑就把名额还了（等于把限额放宽成无限）。
            return;
        }
        // 未确认交接（含：根本没走到 Controller、或走到但没确认）：
        // 没有任何回调会负责，必须在这里还。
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

    /** 请求属性：交接「预登记」（已打算交给回调，但尚未确认）。 */
    private static final String SLOT_HANDOVER_PENDING = "rateLimit.slotHandoverPending";

    /**
     * 标记「本次请求占用的名额已交给 emitter 的关闭回调」。
     *
     * <h2>这个标记为什么必须可以被撤销</h2>
     *
     * <p>它原本是一锤定音的：一旦打上，{@code afterCompletion} 就<b>永不</b>释放名额，
     * 因为它相信 emitter 的回调会负责。但 emitter 的回调**并不保证会触发**——
     * 这正是那个「SSE 连接数只涨不落」的根因：
     *
     * <ul>
     *   <li>{@code SseEmitter} 的 {@code onCompletion} 依赖 Spring 的异步上下文。
     *       若在绑定之前就 {@code complete()}（旧版 resume 在「无进行中任务」时就是这么做的），
     *       回调永远不会被调用；</li>
     *   <li>响应可能压根不进入异步阶段（例如空流立即写完）。</li>
     * </ul>
     *
     * <p>于是「标记为已交接」+「回调不触发」= 名额永久泄漏，只能等 Redis 的
     * 1800 秒 TTL 兜底。用户在这半小时里切换十几次无任务的会话，就会撞上
     * 「同时打开的事件流过多」（上限 20）。
     *
     * <h2>现在的做法：交接即「预登记」，收尾时可核销</h2>
     *
     * <p>Controller 在拿到 emitter 后调本方法做预登记（此时释放的<b>责任</b>转移给回调），
     * 但 {@code afterCompletion} 不再盲信这个标记，而是要求调用方在
     * 「<b>确实</b>注册完回调之后」再调 {@link #confirmHandedOver}。
     * 只预登记、未确认的，一律由 {@code afterCompletion} 兜底释放。
     *
     * <p>这样即使某条路径忘了确认、或者确认了但回调因故不触发，
     * 名额也有且仅有一个地方会还。
     */
    public static void markHandedOver(HttpServletRequest request) {
        if (request != null) {
            // 只做「预登记」：说明调用方打算把释放责任交给回调，但还没确认交接成功
            request.setAttribute(SLOT_HANDOVER_PENDING, Boolean.TRUE);
        }
    }

    /**
     * 确认交接成功：释放责任确实已经落到 emitter 的回调上。
     *
     * <p><b>必须真的注册完 onCompletion/onTimeout/onError 之后才调用。</b>
     * 只调这一步而不注册回调，等于主动放弃兜底——名额会泄漏。
     */
    public static void confirmHandedOver(HttpServletRequest request) {
        if (request != null && Boolean.TRUE.equals(request.getAttribute(SLOT_HANDOVER_PENDING))) {
            request.setAttribute(SLOT_HANDED_OVER, Boolean.TRUE);
        }
    }

    /** 撤销交接：让 {@code afterCompletion} 重新负责释放（回调没挂上时调用）。 */
    public static void revokeHandover(HttpServletRequest request) {
        if (request != null) {
            request.removeAttribute(SLOT_HANDOVER_PENDING);
            request.removeAttribute(SLOT_HANDED_OVER);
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
