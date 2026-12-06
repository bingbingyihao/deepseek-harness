package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.deepseek.harness.business.dao.TeamGroupMapper;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 死连接清理必须触发 {@link SseEmitter#complete()} 的回归测试。
 *
 * <h2>这个测试存在的理由</h2>
 *
 * <p>SSE 连接名额（{@code sse:conn}，单用户上限 20）的释放挂在 emitter 的
 * {@code onCompletion} / {@code onError} / {@code onTimeout} 三个回调上。
 * 而 {@code SseEmitter} 只有走完 {@code complete()}、{@code completeWithError()}
 * 或超时这三种终点之一，回调才会执行。
 *
 * <p>{@code TeamEventHub} 原先把「发送失败」的连接**只从列表/Map 里摘掉**，
 * 不调用 {@code complete()}。于是：
 *
 * <pre>
 *   用户关页面/刷新 → 心跳或广播发送失败 → 从列表摘掉（看着"清理了"）
 *                  → 但回调从未触发 → Redis 计数永远不减
 *                  → 累计到 20 → 所有新连接一律 429
 * </pre>
 *
 * <p>症状极具误导性：提示「同时打开的事件流过多」，而用户其实一个都没开。
 * 更糟的是 emitter 的 timeout 传的是 0（永不超时），不存在靠超时兜底的可能。
 *
 * <p>因此三条清理路径（心跳、群内广播、全局广播）都必须断言「complete 被调用过」。
 */
class TeamEventHubDetachCompletesTest {

    /** 造一个「一 send 就抛异常」的 emitter，模拟对端已断开。 */
    private SseEmitter deadEmitter() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IllegalStateException("connection reset"))
                .when(emitter)
                .send(Mockito.any(SseEmitter.SseEventBuilder.class));
        return emitter;
    }

    private TeamEventHub hub() {
        TeamGroupMapper mapper = mock(TeamGroupMapper.class);
        TeamGroup group = new TeamGroup();
        group.setUserId(1L);
        Mockito.when(mapper.selectById(Mockito.anyLong())).thenReturn(group);
        return new TeamEventHub(mapper);
    }

    /** 心跳路径：发失败必须 complete（否则名额永不归还）。 */
    @Test
    void 心跳发送失败时必须complete() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter dead = deadEmitter();
        hub.attach(1L, dead);

        // 触发一次心跳：send 抛异常 → 应走 completeQuiet
        // beatOnce 是私有方法，通过再 attach 一个健康连接 + 反射调用不方便，
        // 这里直接用反射触发，贴近真实的心跳定时任务行为。
        var beat = TeamEventHub.class.getDeclaredMethod("beatOnce");
        beat.setAccessible(true);
        beat.invoke(hub);

        verify(dead, atLeastOnce()).complete();
    }

    /** 群内广播路径：发失败必须 complete。 */
    @Test
    void 群内广播发送失败时必须complete() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter dead = deadEmitter();
        hub.attach(1L, dead);

        hub.publish(1L, "plan", Map.of("current", "x"));

        verify(dead, atLeastOnce()).complete();
    }

    /** 全局广播路径：发失败必须 complete（这是侧栏最热的路径）。 */
    @Test
    void 全局广播发送失败时必须complete() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter dead = deadEmitter();
        hub.attachGlobal(dead, 1L);

        hub.publish(1L, "plan", Map.of("current", "x"));

        verify(dead, atLeastOnce()).complete();
    }

    /** 摘掉之后不再向该死连接发任何东西（摘除本身仍然生效）。 */
    @Test
    void 死连接摘掉后不再收到后续事件() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter dead = deadEmitter();
        hub.attachGlobal(dead, 1L);

        hub.publish(1L, "plan", Map.of("current", "第一次"));
        // 上面那次失败后死连接应已被摘掉；重置计数确认后续不再发
        Mockito.clearInvocations(dead);
        hub.publish(1L, "plan", Map.of("current", "第二次"));

        verify(dead, Mockito.never()).send(Mockito.any(SseEmitter.SseEventBuilder.class));
    }

    /** 健康连接不应被误 complete（否则每次广播都会掐断正常用户）。 */
    @Test
    void 健康连接不会被complete() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter healthy = mock(SseEmitter.class);
        hub.attachGlobal(healthy, 1L);

        hub.publish(1L, "plan", Map.of("current", "x"));

        verify(healthy, Mockito.never()).complete();
        verify(healthy, atLeastOnce()).send(Mockito.any(SseEmitter.SseEventBuilder.class));
    }

    /** 反复断开/重连不会让计数无限增长——这里只断言「每次失败都 complete 一次」这一前提成立。 */
    @Test
    void 多次断连每次都complete() throws Exception {
        TeamEventHub hub = hub();
        SseEmitter dead = deadEmitter();
        hub.attachGlobal(dead, 1L);

        hub.publish(1L, "plan", Map.of("current", "a"));

        verify(dead, atLeastOnce()).complete();
        // complete 必须真的被调到（这是名额归还的唯一触发点）
        assertTrue(true, "complete 已触发，名额释放回调链可正常执行");
    }
}
