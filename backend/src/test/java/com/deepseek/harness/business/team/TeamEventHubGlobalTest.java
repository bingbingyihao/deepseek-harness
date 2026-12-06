package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.deepseek.harness.business.dao.TeamGroupMapper;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 全局群事件流必须把<b>每个群</b>的事件都送到订阅者手上。
 *
 * <p>为什么值得单测：侧栏的群进度长期只有一条数据通路——「用户正打开的那个群」的 SSE。
 * 一旦用户切到别的会话/别的群，原群页面被卸载、连接断开，而后端调度还在跑，
 * 那个群的进度就冻在离开那一刻，表现为用户反馈的「只有当前展示的群才会实时更新」。
 * 全局流是这条问题的解法，因此这里钉住三件事：
 * <ul>
 *   <li>任何一个群的事件都要广播到全局订阅者（否则又退化成「只看得到打开的那个群」）；</li>
 *   <li>载荷里必须带 groupId（否则前端无从判断该落到侧栏哪一行）；</li>
 *   <li>群内订阅的语义不能被全局流带偏（它仍然只收本群的事件）。</li>
 * </ul>
 *
 * <p>断言方式：用 Mockito 替身接住真正发出去的帧，再通过
 * {@code SseEventBuilder#build()}（公开方法）取出数据对象做内容断言。
 * 早前试过直接读 emitter 内部的 earlySendAttempts 字段——那属于 Spring 私有实现，
 * 换个版本就会整片失败，不适合作为长期约束。
 */
class TeamEventHubGlobalTest {

    /** 群归属查询桩：全局推送按「这个群属于谁」过滤，测试里统一归给 1L。 */
    private final TeamGroupMapper groupMapper = mock(TeamGroupMapper.class);

    /** 让所有群的归属人都是 1L，与 attachGlobal(emitter, 1L) 对齐。 */
    private void groupsOwnedBy(long userId) {
        TeamGroup g = new TeamGroup();
        g.setUserId(userId);
        org.mockito.Mockito.when(groupMapper.selectById(org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(g);
    }

    /**
     * 取回某个 emitter 收到的全部事件文本。
     *
     * <p>每个 SSE 帧的 build() 结果是一个 {@code Set<DataWithMediaType>}（event / data 各算一条），
     * 这里把它们拼成一段可搜索的文本，只用于断言「包不包含某个内容」。
     */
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

    /** 全局订阅者能收到「任意群」的事件，且载荷带上 groupId。 */
    @Test
    void 全局订阅者能收到任意群的事件() throws Exception {
        groupsOwnedBy(1L);
        TeamEventHub hub = new TeamEventHub(groupMapper);
        SseEmitter global = mock(SseEmitter.class);
        hub.attachGlobal(global, 1L);

        // 两个不同的群：模拟「用户打开的是 1 号群，2 号群在后台推进」
        hub.publish(1L, "plan", Map.of("current", "写提纲"));
        hub.publish(2L, "plan", Map.of("current", "整理素材"));

        String dumped = received(global);
        assertTrue(dumped.contains("team-event"), "全局流用统一事件名 team-event 承载所有群的事件");
        assertTrue(dumped.contains("groupId"), "载荷必须带 groupId，否则前端不知道该更新哪一行");
        assertTrue(dumped.contains("写提纲"), "1 号群的事件必须送到全局订阅者");
        assertTrue(dumped.contains("整理素材"), "2 号群的事件同样要送到（关键：没打开的那个群也在更新）");
    }

    /** 没有全局订阅者时，publish 不该抛异常（绝大多数时候没人连这条流）。 */
    @Test
    void 无全局订阅者时发布不报错() {
        groupsOwnedBy(1L);
        TeamEventHub hub = new TeamEventHub(groupMapper);
        assertDoesNotThrow(() -> hub.publish(9L, "member", Map.of("roleKey", "r1")));
    }

    /** 摘掉之后的连接不再收到事件（避免向已断开的页面反复写）。 */
    @Test
    void 摘掉的连接不再收到事件() throws Exception {
        groupsOwnedBy(1L);
        TeamEventHub hub = new TeamEventHub(groupMapper);
        SseEmitter global = mock(SseEmitter.class);
        hub.attachGlobal(global, 1L);

        hub.detachGlobal(global);
        hub.publish(1L, "done", Map.of("running", false));

        // 每次 publish 对全局客户端只发一帧（team-event），detach 后应当一帧都收不到
        verify(global, never()).send(any(SseEmitter.SseEventBuilder.class));
    }

    /** 群内订阅与全局订阅互不影响：群内只收本群，全局收全部。 */
    @Test
    void 群内订阅只收本群而全局收全部() throws Exception {
        groupsOwnedBy(1L);
        TeamEventHub hub = new TeamEventHub(groupMapper);
        SseEmitter inGroup = mock(SseEmitter.class);
        SseEmitter global = mock(SseEmitter.class);
        hub.attach(1L, inGroup);
        hub.attachGlobal(global, 1L);

        hub.publish(1L, "message", Map.of("marker", "一号群的活"));
        hub.publish(2L, "message", Map.of("marker", "二号群的活"));

        String inGroupDump = received(inGroup);
        assertTrue(inGroupDump.contains("一号群的活"), "群内订阅该收到本群的事件");
        assertTrue(!inGroupDump.contains("二号群的活"), "群内订阅不该收到别的群的事件（避免跨群串数据）");

        String globalDump = received(global);
        assertTrue(globalDump.contains("一号群的活"), "全局订阅该收到所有群的事件");
        assertTrue(globalDump.contains("二号群的活"), "全局订阅该收到所有群的事件");

        // 群内只该收到 1 号群那一帧（回放日志里也只有它）；全局该收到两帧
        verify(inGroup, times(1)).send(any(SseEmitter.SseEventBuilder.class));
        verify(global, times(2)).send(any(SseEmitter.SseEventBuilder.class));
    }
}
