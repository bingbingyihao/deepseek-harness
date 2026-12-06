package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.deepseek.harness.business.dao.TeamGroupMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 群事件流的回归测试，覆盖两个真实踩过的坑。
 *
 * <h2>坑一：{@code GET /teams/{id}/events} 整块被注释掉</h2>
 *
 * <p>{@code TeamController#events} 曾连注解带方法体一起被注释进 javadoc，
 * 于是路由根本不存在。前端 {@code TeamChat.vue} 仍在调它，Spring 把
 * {@code /api/v1/teams/2/events} 当成静态资源去解析，抛
 * {@code NoResourceFoundException: No static resource api/v1/teams/2/events} → 500。
 *
 * <p>表现极具误导性：进群页就报 500，群内消息与成员状态完全不动，
 * 而侧栏的全局流（{@code /events/all}）却是好的——很容易误判为「后端没起来」。
 *
 * <p>这类「代码在、注解没在」的缺陷编译期发现不了，肉眼读一段几十行的注释也不容易警觉，
 * 所以这里用反射直接钉住「该路由必须存在且是 SSE」。
 *
 * <h2>坑二：客户端断开后没有被摘掉</h2>
 *
 * <p>{@code TeamEventHub} 原本只有群内 {@code attach}，没有对应的 {@code detach}，
 * 于是页面关闭后 emitter 仍留在 {@code channel.clients} 里：
 * 每次 publish 都要对着一堆死连接发一遍，长期运行会持续堆积。
 * 这不是「功能坏了」，而是「慢性的资源泄漏」，更难被发现。
 */
class TeamEventsEndpointTest {

    // ---------------- 坑一：路由必须真的存在 ----------------

    /**
     * {@code GET /api/v1/teams/{id}/events} 必须存在，且返回 {@link SseEmitter}。
     *
     * <p>断言方式刻意选「反射找方法 + 检查注解」，而不是发 HTTP 请求：
     * 起容器成本高，且这条缺陷的本质就是「注解不在」，直接看注解最贴近病因。
     */
    @Test
    void 群事件流接口必须存在且是SSE() throws Exception {
        Class<?> controller = Class.forName("com.deepseek.harness.business.controller.TeamController");
        var method = java.util.Arrays.stream(controller.getDeclaredMethods())
                .filter(m -> m.getName().equals("events"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "TeamController#events 不存在——前端 /teams/{id}/events 会 500（NoResourceFoundException）"));

        var mapping = method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
        assertNotNull(mapping, "events 方法必须带 @GetMapping，否则不会被注册成路由");
        assertTrue(
                java.util.Arrays.asList(mapping.value()).contains("/{id}/events"),
                "路径必须是 /{id}/events，实际 = " + java.util.Arrays.toString(mapping.value()));
        assertTrue(
                java.util.Arrays.asList(mapping.produces()).stream().anyMatch(p -> p.contains("text/event-stream")),
                "必须声明 produces=text/event-stream，否则前端按 SSE 解析会失败");
        assertEquals(
                SseEmitter.class,
                method.getReturnType(),
                "必须返回 SseEmitter（SSE 长连接），实际 = " + method.getReturnType().getName());

        // 归属校验参数不能少：事件流会推送群内全部过程，不校验等于让人订阅别人的群
        boolean hasUserId = java.util.Arrays.stream(method.getParameters())
                .map(p -> p.getAnnotation(org.springframework.web.bind.annotation.RequestAttribute.class))
                .anyMatch(a -> a != null && "authUserId".equals(a.name()));
        assertTrue(hasUserId, "events 必须接收 authUserId 并做 groupService.require(userId, id)");
    }

    /** 全局流 {@code /events/all} 同样不能被弄丢（它是侧栏进度的唯一数据通路）。 */
    @Test
    void 全局群事件流接口必须存在() throws Exception {
        Class<?> controller = Class.forName("com.deepseek.harness.business.controller.TeamController");
        var method = java.util.Arrays.stream(controller.getDeclaredMethods())
                .filter(m -> m.getName().equals("eventsAll"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("TeamController#eventsAll 不存在，侧栏群进度会彻底不动"));
        var mapping = method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
        assertNotNull(mapping);
        assertTrue(java.util.Arrays.asList(mapping.value()).contains("/events/all"));
        assertEquals(SseEmitter.class, method.getReturnType());
    }

    // ---------------- 坑二：detach 必须真的把连接摘掉 ----------------

    /** 摘掉之后，该连接不再收到该群的事件。 */
    @Test
    void 摘掉的群内连接不再收到事件() throws Exception {
        TeamEventHub hub = new TeamEventHub(mock(TeamGroupMapper.class));
        SseEmitter client = mock(SseEmitter.class);
        hub.attach(7L, client);

        hub.publish(7L, "plan", Map.of("current", "第一版"));
        assertTrue(received(client).contains("第一版"), "attach 之后应当能收到本群事件");

        hub.detach(7L, client);
        // 重置计数，只看 detach 之后还有没有新的 send
        org.mockito.Mockito.clearInvocations(client);
        hub.publish(7L, "plan", Map.of("current", "第二版"));

        verify(client, org.mockito.Mockito.never()).send(any(SseEmitter.SseEventBuilder.class));
        assertFalse(received(client).contains("第二版"), "detach 后的连接不该再收到事件");
    }

    /** 摘掉不存在的群/连接时必须安全（页面关闭早于 publish 清理是常态）。 */
    @Test
    void 摘掉不存在的连接不报错() {
        TeamEventHub hub = new TeamEventHub(mock(TeamGroupMapper.class));
        SseEmitter client = mock(SseEmitter.class);
        // 从未 attach 过的群
        hub.detach(999L, client);
        // attach 过的群，但传了另一个 emitter
        hub.attach(1L, mock(SseEmitter.class));
        hub.detach(1L, client);
        // 重复摘同一条
        hub.detach(1L, client);
    }

    /** attach 会把「本轮已发生的过程」回放给新连接（刷新页面后不该是一片空白）。 */
    @Test
    void 新连接会收到本轮已发生事件的回放() throws Exception {
        TeamEventHub hub = new TeamEventHub(mock(TeamGroupMapper.class));
        hub.publish(3L, "message", Map.of("text", "正发生的事"));

        SseEmitter late = mock(SseEmitter.class);
        hub.attach(3L, late);
        assertTrue(received(late).contains("正发生的事"), "后连上的客户端必须能拿到本轮已回放的过程");
    }

    /** 取回某个 emitter 收到的全部帧内容（拼成可搜索文本，只用于「包不包含」断言）。 */
    private static String received(SseEmitter emitter) throws Exception {
        ArgumentCaptor<SseEmitter.SseEventBuilder> captor = ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter, org.mockito.Mockito.atLeast(0)).send(captor.capture());
        List<String> parts = new ArrayList<>();
        for (SseEmitter.SseEventBuilder builder : captor.getAllValues()) {
            Set<ResponseBodyEmitter.DataWithMediaType> frame = builder.build();
            for (ResponseBodyEmitter.DataWithMediaType item : frame) {
                parts.add(String.valueOf(item.getData()));
            }
        }
        return String.join("|", parts);
    }
}
