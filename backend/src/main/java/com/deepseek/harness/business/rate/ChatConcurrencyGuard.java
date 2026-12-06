package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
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
 * <h2>三个必须踩对的点</h2>
 *
 * <p><b>1. 释放必须幂等。</b>SSE 的 {@code onCompletion} / {@code onTimeout} / {@code onError}
 * 在某些路径下会同时触发（比如超时后连接被回收）。若不幂等，一次连接会 DECR 多次，
 * 计数变成负数，用户反而获得超额名额。
 *
 * <p><b>2. 三条终止路径都要挂。</b>只挂 {@code onCompletion} 是常见错误：
 * 浏览器直接关闭页面走的是 {@code onError}，那条路径不释放，
 * 用户关几个页面后再也发不了消息——而且这个问题只在「真人操作」时才出现，
 * 自动化测试很难发现。
 *
 * <p><b>3. 每个名额都有 TTL 兜底。</b>进程被 {@code kill -9} 时不会有任何回调执行，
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
     * <p>调用方必须做幂等保护（见 {@code MessageController#releaseChatSlotWhenDone}）；
     * 本方法自身不做去重，因为它拿不到「是哪个连接」的信息。
     */
    public void release(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.releaseSlot(RateLimitRules.CHAT_CONCURRENT, String.valueOf(userId));
    }

    /** 释放一个 SSE 连接名额（同样由调用方保证幂等）。 */
    public void releaseSse(Long userId) {
        if (!props.getRateLimit().isEnabled() || userId == null) {
            return;
        }
        limiter.releaseSlot(RateLimitRules.SSE_CONNECTIONS, String.valueOf(userId));
    }
}
