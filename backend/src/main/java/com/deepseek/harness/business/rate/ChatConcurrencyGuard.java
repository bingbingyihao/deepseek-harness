package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 「并发生成任务数」与「SSE 长连接数」的名额管理。
 *
 * <p><b>为什么占位与释放要分成两个类成员</b>：占位在拦截器 {@code preHandle} 里做
 * （那时还拿不到 {@code SseEmitter}），释放必须在拿到 emitter 之后注册到关闭回调。
 * 两边都需要「同一套规则 + 同一套幂等保护」，所以抽到这里，而不是让 Controller 直接摸限流器。
 *
 * <h2>五个必须踩对的点</h2>
 *
 * <p><b>1. 释放必须幂等。</b>同一份名额可能被多条路径释放：SSE 的
 * {@code onCompletion} / {@code onTimeout} / {@code onError} 在某些路径下会同时触发，
 * 拦截器的 {@code afterCompletion} 也会兜一次（请求根本没走到异步阶段时）。
 * 若不幂等，一次连接会 DECR 多次，计数变成负数，用户反而获得超额名额。
 * 因此对外只暴露 {@link Lease#releaseOnce()}，由它内部用 CAS 保证只减一次。
 *
 * <p><b>2. 三条终止路径都要挂。</b>只挂 {@code onCompletion} 是常见错误：
 * 浏览器直接关闭页面走的是 {@code onError}，那条路径不释放，
 * 用户关几个页面后再也发不了消息——而且这个问题只在「真人操作」时才出现，
 * 自动化测试很难发现。
 *
 * <p><b>3. 占位与释放必须一一对应。</b>早期实现只在 emitter 的回调里释放，
 * 于是「占位之后、拿到 emitter 之前」抛异常的路径全部漏释放：
 * {@code sessionService.require} 抛 404/403、并发校验抛 409、
 * 全局并发许可抛 429 都算。每失败一次就永久吃掉一个名额，
 * 累计到上限后<b>哪怕所有会话都删掉了</b>，新对话仍然报「同时进行的任务过多」。
 * 现在由拦截器 {@code afterCompletion} 兜住这些路径（见 {@code RateLimitInterceptor}）。
 *
 * <p><b>4. 同一请求只能占一次名额。</b>SSE 走的是 Servlet 异步模型：
 * 请求先以 {@code REQUEST} 派发进 Controller，返回 {@code SseEmitter} 后开启异步，
 * 结束时容器再以 {@code ASYNC} 派发一次收尾。Spring MVC 在这<b>两次派发中都会调用
 * preHandle</b>，若不加派发类型判定，一次对话就会占掉 2 个名额而只释放 1 个——
 * 表现为「聊 3 轮之后再也发不出消息，提示同时进行的任务过多，但明明没有任何任务在跑」。
 * 判定收敛在拦截器里（只认 {@code DispatcherType.REQUEST}）。
 *
 * <p><b>5. 每个名额都有 TTL 兜底。</b>进程被 {@code kill -9} 时不会有任何回调执行，
 * 计数会永久偏高。Redis 侧的 TTL（规则窗口 × 2）保证这种残留最终会过期。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatConcurrencyGuard {

    private final RateLimiter limiter;
    private final HarnessProperties props;

    /**
     * 释放一个并发生成名额。
     *
     * <p>不幂等：调用方必须走 {@link Lease#releaseOnce()}。
     * 本方法保留为 public 仅供「明确知道自己在做什么」的场景（如测试）直接调用。
     */
    public void release(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.releaseSlot(RateLimitRules.CHAT_CONCURRENT, String.valueOf(userId));
    }

    /** 释放一个 SSE 连接名额（同样不幂等，调用方应走 {@link Lease}）。 */
    public void releaseSse(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.releaseSlot(RateLimitRules.SSE_CONNECTIONS, String.valueOf(userId));
    }

    /**
     * 为一次已成功占位的请求生成「名额租约」。
     *
     * <p>租约把「减多少次」收敛成一个开关：无论后续是从 emitter 关闭回调释放，
     * 还是从拦截器 {@code afterCompletion} 兜底释放，都只会真正执行一次。
     *
     * @param userId 占位时使用的用户 id（与 {@code acquireSlot} 的 key 后缀必须一致）
     * @param sse {@code true} 表示这是 SSE 连接名额，{@code false} 表示并发生成名额
     */
    public Lease newLease(Long userId, boolean sse) {
        return new Lease(sse ? () -> releaseSse(userId) : () -> release(userId));
    }

    /**
     * 一次占位对应的释放凭据（幂等）。
     *
     * <p>刻意做成独立类型而不是 {@code AtomicBoolean} + {@code Runnable} 两个参数：
     * 两参数版本很容易在某个调用点传反，而传反的后果是「减错规则的名额」——
     * 既不会报错也不会立刻露馅，只是把限流数字慢慢搅乱。
     */
    public static final class Lease {

        private final AtomicBoolean released = new AtomicBoolean(false);

        private final Runnable onRelease;

        Lease(Runnable onRelease) {
            this.onRelease = onRelease;
        }

        /** 释放名额；重复调用直接忽略（幂等）。 */
        public void releaseOnce() {
            if (released.compareAndSet(false, true)) {
                onRelease.run();
            }
        }

        /** 是否已经释放过（测试与排障用）。 */
        public boolean isReleased() {
            return released.get();
        }
    }
}
