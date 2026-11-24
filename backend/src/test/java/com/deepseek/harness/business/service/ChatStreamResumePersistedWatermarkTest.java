package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 「切走再切回」时的续播去重测试（P2 回归保护）。
 *
 * <p><b>场景还原</b>：用户在一轮生成过程中切到别的会话，再切回来。前端会先
 * {@code loadMessages} 把库内容铺上去（从而看到了本轮已落库的思考与工具卡），
 * 然后接入续播。若续播从此处的「整轮事件」开始重放，同一段过程就出现两遍——
 * 这正是用户看到的「输出增量之后又把全量会话记录输出了一遍」。
 *
 * <p>修法：后端维护「已落库水位」（{@link ChatStreamService.Run#markPersisted()}），
 * 客户端声明「我已持有库内内容」（{@code loaded=true}）时从该水位续播。
 * 这里钉住三条不变量：
 * <ol>
 *   <li>声明已持有库内内容时，不重放已落库的那一段；</li>
 *   <li>未落库的部分仍要补齐（否则用户会看到内容缺一段）；</li>
 *   <li>发送方首次接入（没有库内内容）仍须从头发一遍，否则界面上什么都没有。</li>
 * </ol>
 */
class ChatStreamResumePersistedWatermarkTest {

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

        List<String> ids() {
            List<String> ids = new ArrayList<>();
            for (String line : lines) {
                if (line.startsWith("id:")) {
                    ids.add(line.substring("id:".length()).trim());
                }
            }
            return ids;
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

    @Test
    void 声明持有库内内容时只补未落库的一段() {
        ChatStreamService.Run run = newRun();
        record(run, 4);
        // 前 4 条对应的内容已落库（例如一轮工具调用结束、过程行写进 chat_message）
        run.markPersisted();
        // 之后又产生了 2 条尚未落库的事件
        record(run, 2);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, 0L, 0L, true);

        assertEquals(List.of(run.runId + "-5", run.runId + "-6"), emitter.ids(), "已落库的 1..4 不应重放，未落库的 5、6 必须补齐");
    }

    @Test
    void 未声明持有库内内容时从头回放() {
        ChatStreamService.Run run = newRun();
        record(run, 4);
        run.markPersisted();

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, 0L, 0L, false);

        assertEquals(4, emitter.ids().size(), "发送方首次接入没有库内容，必须从头回放");
    }

    @Test
    void 显式游标优先于已落库水位() {
        ChatStreamService.Run run = newRun();
        record(run, 4);
        run.markPersisted();
        record(run, 2);

        // 客户端明确说「我看到第 5 条」：以此为准确补 6，不用水位覆盖它
        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, run.runId, 5L, true);

        assertEquals(List.of(run.runId + "-6"), emitter.ids(), "显式游标更精确，应优先");
    }

    @Test
    void 水位只前进不后退() {
        ChatStreamService.Run run = newRun();
        record(run, 2);
        run.markPersisted();
        record(run, 3);
        // 再标一次不是「回退」，而是把水位推进到当前序号
        run.markPersisted();
        record(run, 1);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, 0L, 0L, true);

        assertEquals(List.of(run.runId + "-6"), emitter.ids(), "水位应覆盖到 5，仅第 6 条未落库");
    }

    @Test
    void 全程未落库时续播仍从头补齐() {
        ChatStreamService.Run run = newRun();
        record(run, 3);

        CapturingEmitter emitter = new CapturingEmitter();
        run.attach(emitter, 0L, 0L, true);

        // 水位为 0：说明一条都没落库，此时「已持有库内内容」并不成立，
        // 但如果真的声明了 loaded=true，最坏结果是回放全部（内容重复但不会丢）
        assertEquals(3, emitter.ids().size(), "水位为 0 时退化为全量回放，绝不丢内容");
    }

    @Test
    void 落库水位不影响新接入客户端的完整性() {
        ChatStreamService.Run run = newRun();
        record(run, 2);
        run.markPersisted();

        CapturingEmitter first = new CapturingEmitter();
        run.attach(first, 0L, 0L, false);
        CapturingEmitter second = new CapturingEmitter();
        run.attach(second, 0L, 0L, true);

        assertEquals(2, first.ids().size(), "新客户端（无库内容）应拿到全部 2 条");
        assertTrue(second.ids().isEmpty(), "持有库内容且全部已落库时，续播不应再吐任何事件");
    }
}
