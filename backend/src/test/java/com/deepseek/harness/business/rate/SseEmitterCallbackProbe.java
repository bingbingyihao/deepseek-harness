package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 探明 {@link SseEmitter} 在没有 Servlet 上下文时的回调行为。
 *
 * <p>这个类不是「守卫用例」，而是**认知记录**：它把「裸 SseEmitter 不会触发回调」
 * 这条事实固定下来，避免以后有人（包括我）以为「先注册后 complete」就能解决问题。
 *
 * <p>结论：SSE 的名额释放**不能依赖 onCompletion**，因为：
 * <ul>
 *   <li>在单测里（无 Servlet 上下文）任何顺序都不触发；</li>
 *   <li>在真实请求里，只有被 Spring 处理并绑定到 async context 之后才会触发，
 *       而「哪些路径能走到绑定」并不可控（例如 resume 无任务时立刻 complete，
 *       Spring 可能直接把响应写完、根本不进入异步阶段）。</li>
 * </ul>
 *
 * <p>因此真正可靠的兜底是拦截器的 {@code afterCompletion}——它一定会执行。
 * 但那里目前会因为 {@code markHandedOver} 而跳过释放，这才是需要重新设计的地方。
 */
class SseEmitterCallbackProbe {

    @Test
    void 无Servlet上下文时_先complete_不触发() {
        SseEmitter e = new SseEmitter(0L);
        AtomicInteger n = new AtomicInteger();
        e.complete();
        e.onCompletion(n::incrementAndGet);
        assertEquals(0, n.get(), "没有 async context 时 complete 不触发回调");
    }

    @Test
    void 无Servlet上下文时_先注册后complete_同样不触发() {
        SseEmitter e = new SseEmitter(0L);
        AtomicInteger n = new AtomicInteger();
        e.onCompletion(n::incrementAndGet);
        e.complete();
        // 关键事实：即便顺序正确，没有 async context 仍然不触发
        assertEquals(0, n.get(), "回调依赖 Spring 的异步上下文，单测里不可用");
    }

    @Test
    void 无Servlet上下文时_completeWithError_同样不触发() {
        SseEmitter e = new SseEmitter(0L);
        AtomicInteger n = new AtomicInteger();
        e.onError(err -> n.incrementAndGet());
        e.completeWithError(new RuntimeException("boom"));
        assertEquals(0, n.get());
    }
}
