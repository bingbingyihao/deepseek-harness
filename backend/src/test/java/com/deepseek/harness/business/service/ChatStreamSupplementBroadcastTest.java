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

    /**
     * 补充条数不再设硬上限：连补 20 条都必须被接受。
     *
     * <p><b>为什么必须钉住</b>：历史实现有一条 {@code MAX_SUPPLEMENTS_PER_RUN = 5} 的硬上限，
     * 第 6 条直接抛 429。真实长任务里用户「看到跑偏就补一句」往往十几次，
     * 被硬拦住只能中断重发——已经跑完的探测结果白丢，还要重新组织语言。
     * 现在放开条数限制（单条字符上限与轮次边界注入这两道约束照旧），
     * 这里用 20 条（原来软提示阈值本身）来锁住「不会再因为条数被拒」。
     */
    @Test
    void 补充条数不再有硬上限() throws Exception {
        Long sessionId = 11L;
        ChatStreamService.Run run = new ChatStreamService.Run(sessionId);
        ChatStreamService service = serviceWithRun(sessionId, run);

        for (int i = 1; i <= 20; i++) {
            assertEquals(1, service.supplement(sessionId, "第 " + i + " 条补充"), "第 " + i + " 条补充不应被拒绝");
        }
        assertEquals(20, run.supplementCount.get(), "20 条补充应全部入队计数");
    }

    /**
     * 补充内容里的附件引用要原样保留在注入上下文里。
     *
     * <p><b>为什么必须钉住</b>：前端会把附件拼成 {@code [附件] 名字: 链接} 附在补充正文后面。
     * 后端如果对补充内容做「摘要化」或截断处理，附件链接就会在注入模型前丢掉，
     * 表现就是「用户补了日志，agent 却一直追问要日志」。
     */
    @Test
    void 补充内容里的附件引用原样进入模型上下文() throws Exception {
        Long sessionId = 12L;
        ChatStreamService.Run run = new ChatStreamService.Run(sessionId);
        ChatStreamService service = serviceWithRun(sessionId, run);

        String content = "补上刚才那份日志\n[附件] app.log: https://oss.example.com/attachments/202601/app.log";
        service.supplement(sessionId, content);

        List<Map<String, Object>> messages = new ArrayList<>();
        java.lang.reflect.Method inject =
                ChatStreamService.class.getDeclaredMethod("injectSupplements", ChatStreamService.Run.class, List.class);
        inject.setAccessible(true);
        inject.invoke(service, run, messages);

        assertEquals(1, messages.size(), "应注入一条补充说明消息");
        String injected = String.valueOf(messages.get(0).get("content"));
        assertTrue(
                injected.contains("[附件] app.log: https://oss.example.com/attachments/202601/app.log"),
                "附件引用必须原样保留，否则 agent 拿不到附件地址");
    }
}
