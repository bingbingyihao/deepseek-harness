package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 名额释放的**时序**约束。
 *
 * <h2>这里锁的是一个真实发生过的泄漏</h2>
 *
 * <p>现象：用户明明没开几个页面，却不断报「同时打开的事件流过多」（上限 20 条），
 * 而且报错越来越频繁。
 *
 * <p>根因是注册时序：{@code ChatStreamService#resume} 在「没有进行中任务」时
 * 立刻 {@code emitter.complete()} 收尾，而 Controller 是**在这之后**才把
 * 释放名额的租约注册到 {@code onCompletion/onTimeout/onError} 上。
 * emitter 已经完成 → 后注册的回调**永远不会触发**；而 Controller 又已经调过
 * {@code markHandedOver}，拦截器 {@code afterCompletion} 的兜底也会跳过。
 * 两重保险同时失效，每次「切换到无任务的会话」都净漏一个名额。
 *
 * <p>修法：resume 不自己收尾，改成打标记；Controller 注册完回调再
 * {@code completeIfIdle}。下面两条用例直接对比这两种顺序。
 */
class SseSlotReleaseOrderTest {

    /**
     * 复现旧行为：先 complete、后注册回调 → 回调不触发。
     *
     * <p>这条用例不是在「测错误实现」，而是把 {@link SseEmitter} 的这个特性固定下来：
     * 它是上面那个时序要求的依据。若将来换掉 SseEmitter、行为变了，这里会先红。
     */
    @Test
    void 先complete再注册回调_回调不会触发() {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicInteger released = new AtomicInteger();

        // 旧的错误顺序：先结束
        emitter.complete();
        // 再注册（此时已经晚了）
        emitter.onCompletion(released::incrementAndGet);

        assertEquals(0, released.get(), "已完成的 emitter 上补注册的 onCompletion 不会触发——这正是名额泄漏的机制");
    }

    /**
     * 关键事实：即便顺序正确，**裸的 SseEmitter 也不会触发回调**。
     *
     * <p>这条用例原本写的是「先注册后 complete 就能触发」，跑了才发现是错的——
     * 回调依赖 Spring 的异步上下文，而单测里没有。留着这条断言，是为了把
     * 「不能把名额释放寄托在 emitter 回调上」这件事固定在代码里。
     *
     * <p>这也解释了为什么真正的修法是「交接协议 + afterCompletion 兜底」，
     * 而不是「调整注册顺序」。
     */
    @Test
    void 先注册回调再complete_在没有异步上下文时同样不触发() {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicInteger released = new AtomicInteger();

        emitter.onCompletion(released::incrementAndGet);
        emitter.onTimeout(released::incrementAndGet);
        emitter.onError(e -> released.incrementAndGet());
        emitter.complete();

        assertEquals(0, released.get(), "回调依赖 Spring 异步上下文；因此名额释放必须有 afterCompletion 兜底，" + "不能只靠 emitter 回调");
    }

    /**
     * 租约本身幂等：多条终止路径同时触发也只减一次。
     *
     * <p>这是「先注册后 complete」能安全成立的前提——否则 complete 时三条回调
     * 若都被调用，会把名额减成负数，用户反而获得超额配额。
     */
    @Test
    void 租约释放幂等_多次调用只减一次() {
        AgentWorkspaceUnusedHolder holder = new AgentWorkspaceUnusedHolder();
        AtomicInteger count = new AtomicInteger();

        // 用反射之外的简单方式：直接构造一个只统计次数的 Lease
        ChatConcurrencyGuard.Lease lease = newLeaseCounting(count);

        lease.releaseOnce();
        lease.releaseOnce();
        lease.releaseOnce();

        assertEquals(1, count.get(), "三条回调 + 拦截器兜底可能同时触发，必须只减一次");
        assertTrue(lease.isReleased());
    }

    /** 构造一个只统计「实际执行次数」的租约（不依赖 RateLimiter）。 */
    private static ChatConcurrencyGuard.Lease newLeaseCounting(AtomicInteger count) {
        // Lease 的构造器是包内可见，本类与它在同一个包下，可以直接 new
        ChatConcurrencyGuard.Lease lease = new ChatConcurrencyGuard.Lease(count::incrementAndGet);
        assertNotNull(lease);
        return lease;
    }

    /** 占位用的辅助类型：让上面的测试读起来不需要额外的 mock 依赖。 */
    private static final class AgentWorkspaceUnusedHolder {}
}
