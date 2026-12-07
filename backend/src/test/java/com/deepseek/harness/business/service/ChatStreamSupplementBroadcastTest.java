package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 补充说明的广播语义测试（P1 回归保护）。
 *
 * <p><b>为什么必须有</b>：补充说明原本只「入队 + 落库」，SSE 上只回一个含 {@code count}
 * 的 {@code supplement_applied}，不含内容本身。于是「用户补了什么」在直播时完全靠前端本地插行，
 * 用户一旦切走会话，这句话就从界面上消失，只能等本轮结束做一次全量同步才重新出现——
 * 也就是「追加的提问不见了，过一会儿切一下才出来」。
 *
 * <p>修法是落库后广播一条带内容的 {@code supplement} 业务事件。这里钉住三条：
 * <ol>
 *   <li>事件名与内容都要下发（前端据此插入补充行，不再依赖本地状态）；</li>
 *   <li>事件要进可回放的日志（切走再回来仍能看到它）；</li>
 *   <li>没有进行中任务时不广播（此时由调用方提示用户直接发送）。</li>
 * </ol>
 */
class ChatStreamSupplementBroadcastTest {

    /** 记录被发送的帧文本；非文本 part（业务数据对象）单独留存以便断言内容。 */
    private static final class CapturingEmitter extends SseEmitter {
        final List<String> lines = new ArrayList<>();
        final List<Object> dataObjects = new ArrayList<>();

        @Override
        public void send(SseEventBuilder builder) {
            for (DataWithMediaType part : builder.build()) {
                if (!(part.getData() instanceof String text)) {
                    dataObjects.add(part.getData());
                    continue;
                }
                for (String line : text.replace("\r\n", "\n").split("\n")) {
                    if (!line.isEmpty()) {
                        lines.add(line);
                    }
                }
            }
        }
    }

    /** 构造一个只用到 supplement 路径的服务实例（messageService 用 mock 吞掉落库）。 */
    @SuppressWarnings("unchecked")
    private ChatStreamService serviceWithRun(Long sessionId, ChatStreamService.Run run) throws Exception {
        MessageService messageService = Mockito.mock(MessageService.class);
        when(messageService.save(any(), anyString(), anyString(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null,
                messageService,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        Field field = ChatStreamService.class.getDeclaredField("activeRuns");
        field.setAccessible(true);
        Map<Long, ChatStreamService.Run> activeRuns = (Map<Long, ChatStreamService.Run>) field.get(service);
        if (run != null) {
            activeRuns.put(sessionId, run);
        }
        return service;
    }

    private static long countEvent(CapturingEmitter emitter, String name) {
        return emitter.lines.stream()
                .filter(l -> l.startsWith("event:")
                        && l.substring("event:".length()).trim().equals(name))
                .count();
    }

    @Test
    void 补充说明以带内容的事件广播并可回放() throws Exception {
        Long sessionId = 7L;
        ChatStreamService.Run run = new ChatStreamService.Run(sessionId);
        ChatStreamService service = serviceWithRun(sessionId, run);

        CapturingEmitter live = new CapturingEmitter();
        run.attach(live, 0L, 0L, false);
        assertEquals(1, service.supplement(sessionId, "顺便把 migrate 脚本也补上"));

        assertEquals(1, countEvent(live, "supplement"), "在线客户端必须收到 supplement 事件");

        // 关键：事件进了可回放的日志。模拟「切走再回来」——新客户端接入应能补上这句话，
        // 而不是像以前那样只能用一次全量同步兜底。
        CapturingEmitter rejoined = new CapturingEmitter();
        run.attach(rejoined, 0L, 0L, false);
        assertEquals(1, countEvent(rejoined, "supplement"), "切回会话必须还能拿到这条补充说明");
        // 内容随事件下发：Spring 只在写响应时才序列化，因此这里断言对象里的原始值
        assertTrue(
                rejoined.dataObjects.stream()
                        .anyMatch(o -> o instanceof Map<?, ?> m && "顺便把 migrate 脚本也补上".equals(m.get("content"))),
                "事件里要带补充内容本身，前端才能插出那句补充");
    }

    @Test
    void 补充说明事件占用事件序号() throws Exception {
        Long sessionId = 8L;
        ChatStreamService.Run run = new ChatStreamService.Run(sessionId);
        ChatStreamService service = serviceWithRun(sessionId, run);

        CapturingEmitter live = new CapturingEmitter();
        run.attach(live, 0L, 0L, false);
        service.supplement(sessionId, "换个思路试试");

        assertTrue(
                live.lines.stream().anyMatch(l -> l.startsWith("id:" + run.runId + "-")),
                "补充说明是业务事件，必须带游标，否则续播无法判断它是否已收到");
    }

    @Test
    void 没有进行中任务时不广播() throws Exception {
        ChatStreamService service = serviceWithRun(9L, null);
        assertEquals(0, service.supplement(9L, "这句没人收"), "无进行中任务时应返回 0，由调用方提示用户直接发送");
    }

    @Test
    void 空白补充被拒绝() throws Exception {
        Long sessionId = 10L;
        ChatStreamService.Run run = new ChatStreamService.Run(sessionId);
        ChatStreamService service = serviceWithRun(sessionId, run);

        try {
            service.supplement(sessionId, "   ");
            org.junit.jupiter.api.Assertions.fail("空白补充应被拒绝");
        } catch (com.deepseek.harness.common.BizException e) {
            assertEquals(400, e.getCode());
        }
    }
}
