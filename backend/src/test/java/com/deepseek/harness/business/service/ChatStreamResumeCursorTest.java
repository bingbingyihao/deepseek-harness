package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 续播游标语义测试（P0 回归保护）。
 *
 * <p><b>为什么必须有这组测试</b>：续播原本是「整轮无条件重放事件日志」，
 * 而前端在续播之前往往已经从 {@code chat_message} 拉过一遍本轮已落库的过程行，
 * 于是两份内容叠加在同一个界面上——观感是「输出增量之后又把全量会话记录输出了一遍」。
 * 修法是给每条业务事件编号（游标 {@code <runId>-<seq>}），续播时按游标只补缺口。
 *
 * <p>这类缺陷极难在手工点验中稳定复现（依赖切会话、工具执行时长、回放缓冲是否被裁），
 * 因此把几条不变量固化成测试：
 * <ol>
 *   <li>新客户端（无游标）回放全部事件；</li>
 *   <li>带本轮游标只回放其后的事件，不重复也不漏；</li>
 *   <li>游标早于日志起点（已被环形上限裁掉）时先给 {@code replay_gap}；</li>
 *   <li>游标属于上一轮时不按序号比较，否则会静默丢内容。</li>
 * </ol>
 *
 * <p>断言针对「事件名 + 游标 id」，不去断言 data 体的序列化形式：
 * 后者取决于框架选用的消息转换器，属于易变细节。
 */
class ChatStreamResumeCursorTest {

    /** 记录被发送的帧文本（按行拆开，便于区分事件名 / id / 数据行）。 */
    private static final class CapturingEmitter extends SseEmitter {
        final List<String> lines = new ArrayList<>();

        @Override
        public void send(SseEventBuilder builder) {
            for (DataWithMediaType part : builder.build()) {
                if (!(part.getData() instanceof String text)) {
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

    private static ChatStreamService.Run newRun() {
        return new ChatStreamService.Run(1L);
    }

    private static void record(ChatStreamService.Run run, int n) {
        for (int i = 1; i <= n; i++) {
            run.recordAndSend("message_delta", Map.of("text", "t" + i));
        }
    }

    /** 已发送的事件名序列（按出现顺序）。 */
    private static List<String> sentEvents(CapturingEmitter emitter) {
        List<String> names = new ArrayList<>();
        for (String line : emitter.lines) {
            if (line.startsWith("event:")) {
                names.add(line.substring("event:".length()).trim());
            }
        }
        return names;
    }

    /**
     * 已发送的游标 id 序列。
     *
     * <p>只有业务事件会带 id（控制帧刻意不占号），因此这个序列可精确回答
     * 「回放了哪几号事件、有没有重复」。
     */
    private static List<String> sentIds(CapturingEmitter emitter) {
        List<String> ids = new ArrayList<>();
        for (String line : emitter.lines) {
            if (line.startsWith("id:")) {
                ids.add(line.substring("id:".length()).trim());
            }
        }
        return ids;
    }

    private static long countEvent(CapturingEmitter emitter, String name) {
        return sentEvents(emitter).stream().filter(name::equals).count();
    }

    @Test
    void 无游标的新客户端回放全部事件() {
        ChatStreamService.Run run = newRun();
        record(run, 3);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, 0L, 0L, false);

        assertEquals(
                List.of(run.runId + "-1", run.runId + "-2", run.runId + "-3"), sentIds(emitter), "无游标应回放本轮全部事件且不重复");
    }

    @Test
    void 带本轮游标只回放缺口且不重复() {
        ChatStreamService.Run run = newRun();
        record(run, 5);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, run.runId, 2L, false);

        assertEquals(List.of(run.runId + "-3", run.runId + "-4", run.runId + "-5"), sentIds(emitter), "回放内容不能重复也不能漏");
    }

    @Test
    void 游标已是最新时不回放任何内容() {
        ChatStreamService.Run run = newRun();
        record(run, 4);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, run.runId, 4L, false);

        assertTrue(sentIds(emitter).isEmpty(), "已收到全部事件时续播不应再吐出任何内容");
        assertTrue(sentEvents(emitter).isEmpty());
    }

    @Test
    void 跨轮游标不按序号比较而是回放本轮全部() {
        ChatStreamService.Run run = newRun();
        record(run, 3);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, run.runId - 1, 3L, false);

        assertEquals(3, sentIds(emitter).size(), "跨轮游标必须按新客户端处理，回放本轮全部事件");
    }

    @Test
    void 游标早于日志起点时先给缺口再回放现有事件() {
        ChatStreamService.Run run = newRun();
        record(run, ChatStreamService.MAX_LOG_EVENTS + 5);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, run.runId, 1L, false);

        assertEquals("replay_gap", sentEvents(emitter).stream().findFirst().orElse(""), "游标早于日志起点时必须先告知缺口，让前端与库对齐");
        assertEquals(ChatStreamService.MAX_LOG_EVENTS, countEvent(emitter, "message_delta"), "缺口通知之外应回放现有全部事件，不能丢后续增量");
        assertEquals(ChatStreamService.MAX_LOG_EVENTS, sentIds(emitter).size(), "只有业务事件占号");
    }

    @Test
    void 心跳不写入事件日志也不占业务序号() {
        ChatStreamService.Run run = newRun();
        record(run, 2);

        CapturingEmitter live = new CapturingEmitter();
        run.attach(live, 0L, 0L, false);
        int idsBefore = sentIds(live).size();
        run.heartbeat();
        assertEquals(1, countEvent(live, "heartbeat"), "心跳应广播给存活客户端");
        assertEquals(idsBefore, sentIds(live).size(), "心跳不得占用事件序号");

        CapturingEmitter fresh = new CapturingEmitter();
        run.attach(fresh, 0L, 0L, false);
        assertEquals(2, countEvent(fresh, "message_delta"), "心跳不得写进可回放的事件日志");
    }

    @Test
    void 每个运行的游标互不重叠() {
        ChatStreamService.Run first = newRun();
        ChatStreamService.Run second = newRun();
        assertTrue(second.runId > first.runId, "每次运行必须取到不同的 runId，否则跨轮游标会混用");
    }
}
