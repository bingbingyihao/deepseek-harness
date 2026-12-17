package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * 模型流收尾判定、空闲看门狗与解析逻辑的回归测试。
 *
 * <p>覆盖本次针对「莫名中断」的修复：区分「正常答完 / 被截断 / 静默断流」、读取阶段空闲看门狗的
 * 生效条件、以及断流时不下发（可能被截断的）工具调用。这些判定一旦退化，断流又会被当作正常完成，
 * 用户只会看到回复莫名截断却没有任何报错——正是难以排查的故障形态。
 */
class DeepSeekClientStreamOutcomeTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private DeepSeekClient client() {
        // 第二个参数是安全配置；测试里不需要跳过证书校验，用默认值即可。
        // @PostConstruct 不会在手动 new 时自动执行，这里显式调用一次，
        // 否则 httpClient 会停留在 null。
        DeepSeekClient c = new DeepSeekClient(mapper, new HarnessProperties());
        c.initHttpClient();
        return c;
    }

    /** 驱动真实解析逻辑（不联网）：喂入构造好的 SSE 文本。 */
    private DeepSeekClient.StreamOutcome consume(
            String sse, StringBuilder text, List<DeepSeekClient.ToolCallRef> calls) {
        return client().consumeStream(
                        new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                        delta -> {
                            if (delta.content() != null) {
                                text.append(delta.content());
                            }
                        },
                        calls::add,
                        null,
                        null,
                        null,
                        null);
    }

    /**
     * 模拟 JDK HttpClient 的响应流语义：阻塞读会因 close() 被唤醒并抛 IOException。
     *
     * <p>该语义已对真实响应流实测确认（close 后约 2ms 即中断读取），
     * 这里用一个可控的替身复现它，避免单测依赖真实网络。
     */
    private static final class CloseUnblocksReadStream extends InputStream {
        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicBoolean closeCalled = new AtomicBoolean(false);

        @Override
        public int read() throws IOException {
            try {
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (closeCalled.get()) {
                throw new IOException("closed");
            }
            return -1;
        }

        @Override
        public void close() {
            closeCalled.set(true);
            closed.countDown();
        }

        boolean closeCalled() {
            return closeCalled.get();
        }
    }

    // ---------------- 收尾判定 ----------------

    /** 正常收尾：收到 [DONE]。 */
    @Test
    void 收到DONE标记不算断流() {
        DeepSeekClient.StreamOutcome outcome = new DeepSeekClient.StreamOutcome(null, true);
        assertFalse(outcome.interrupted(), "有 [DONE] 说明是正常收尾");
        assertFalse(outcome.truncated());
    }

    /** 上游只给 finish_reason（不少兼容厂商不发 [DONE]）：同样不算断流。 */
    @Test
    void 有finish_reason不算断流() {
        assertFalse(new DeepSeekClient.StreamOutcome("stop", false).interrupted(), "有 finish_reason 说明是正常收尾");
    }

    /** 两者都缺失 = 静默断流（本次修复的核心判定）。 */
    @Test
    void 无DONE且无finish_reason判定为断流() {
        assertTrue(new DeepSeekClient.StreamOutcome(null, false).interrupted());
    }

    /** 长度截断必须可识别：用于向用户提示「内容可能不完整」。 */
    @Test
    void length视为截断而非断流() {
        DeepSeekClient.StreamOutcome outcome = new DeepSeekClient.StreamOutcome("length", true);
        assertTrue(outcome.truncated());
        assertFalse(outcome.interrupted(), "截断带有结束信号，不应算断流");
    }

    /** tool_calls 收尾属于正常完成。 */
    @Test
    void tool_calls收尾不算断流也不截断() {
        DeepSeekClient.StreamOutcome outcome = new DeepSeekClient.StreamOutcome("tool_calls", true);
        assertFalse(outcome.interrupted());
        assertFalse(outcome.truncated());
    }

    // ---------------- 空闲看门狗 ----------------

    /**
     * 空闲看门狗：上游「只挂不断」时应主动关闭底层流，使阻塞读被中断并标记超时。
     *
     * <p>必要性：{@code HttpRequest.timeout} 只覆盖到响应头到达，响应体读取阶段没有任何超时，
     * 没有该看门狗时本轮会永久卡住且不产生任何事件（前端只看到「一直生成中」）。
     */
    @Test
    void 空闲看门狗在无数据时关闭流并标记超时() throws Exception {
        CloseUnblocksReadStream underlying = new CloseUnblocksReadStream();
        DeepSeekClient.IdleWatchdogInputStream watchdog = new DeepSeekClient.IdleWatchdogInputStream(underlying, 200);
        watchdog.start();
        try {
            long start = System.currentTimeMillis();
            assertThrows(IOException.class, watchdog::read, "看门狗关闭流后，阻塞读应被中断");
            long elapsed = System.currentTimeMillis() - start;
            assertTrue(elapsed < 10_000, "应在空闲上限附近被唤醒，而不是一直阻塞，实际 " + elapsed + "ms");
            assertTrue(underlying.closeCalled(), "看门狗应主动关闭底层流");
            assertTrue(watchdog.timedOut(), "应标记为超时，供上层区分「上游挂死」与普通读取失败");
        } finally {
            watchdog.stop();
        }
    }

    /** 持续有数据时看门狗不得误杀（长回复不能被当成挂死）。 */
    @Test
    void 持续有数据时看门狗不触发() throws Exception {
        byte[] payload = "data: hello\n\n".getBytes(StandardCharsets.UTF_8);
        DeepSeekClient.IdleWatchdogInputStream watchdog =
                new DeepSeekClient.IdleWatchdogInputStream(new ByteArrayInputStream(payload), 300);
        watchdog.start();
        try {
            List<Byte> read = new ArrayList<>();
            int b;
            while ((b = watchdog.read()) >= 0) {
                read.add((byte) b);
                Thread.sleep(20); // 每 20ms 读一个字节，始终有活动
            }
            assertEquals(payload.length, read.size(), "数据应被完整读出");
            assertFalse(watchdog.timedOut(), "持续有数据时不得判定超时");
        } finally {
            watchdog.stop();
        }
    }

    // ---------------- 解析与工具调用 ----------------

    /** 正常结束的流应给出非断流结论，且正文正确拼接。 */
    @Test
    void 解析正常SSE流并给出非断流结论() {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        StringBuilder text = new StringBuilder();
        DeepSeekClient.StreamOutcome outcome = consume(sse, text, new ArrayList<>());

        assertEquals("你好", text.toString(), "正文增量应被正确拼接");
        assertFalse(outcome.interrupted(), "带 [DONE] 的流不应判定为断流");
        assertEquals("stop", outcome.finishReason());
    }

    /** 没有结束信号的流必须被判定为断流，而不是「答完了」。 */
    @Test
    void 解析被截断的SSE流判定为断流() {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"说到一半\"}}]}\n\n";
        StringBuilder text = new StringBuilder();
        DeepSeekClient.StreamOutcome outcome = consume(sse, text, new ArrayList<>());

        assertEquals("说到一半", text.toString(), "已收到的内容仍应保留（收尾会照常落库）");
        assertTrue(outcome.interrupted(), "缺少 [DONE]/finish_reason 必须判定为断流");
    }

    /** 工具调用参数跨片累积：正常收尾时下发拼接完整的调用。 */
    @Test
    void 正常流会下发累积完成的工具调用() {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"\\\"a.txt\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();
        consume(sse, new StringBuilder(), calls);

        assertEquals(1, calls.size(), "应下发一个累积完成的工具调用");
        assertEquals("read_file", calls.get(0).name());
        assertEquals("{\"path\":\"a.txt\"}", calls.get(0).arguments(), "跨片参数应被正确拼接");
    }

    /** 断流时不下发工具调用：参数可能只是半个 JSON，执行风险高于收益。 */
    @Test
    void 断流时不下发工具调用() {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                + "\"function\":{\"name\":\"delete_path\",\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n";
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();
        DeepSeekClient.StreamOutcome outcome = consume(sse, new StringBuilder(), calls);

        assertTrue(outcome.interrupted(), "该流没有结束信号，应判定为断流");
        assertTrue(calls.isEmpty(), "断流时不得下发（可能被截断的）工具调用");
    }

    /** 只有 usage、没有 choices 的空块不得抛异常。 */
    @Test
    void 无choices的空块不抛异常() {
        DeepSeekClient.StreamOutcome outcome = consume(
                "data: {\"usage\":{\"prompt_tokens\":10}}\n\ndata: [DONE]\n\n", new StringBuilder(), new ArrayList<>());
        assertFalse(outcome.interrupted());
    }

    /** 上游以 error 字段回错误时应抛出，而不是静默当作正常结束。 */
    @Test
    void 流中出现error字段应抛出() {
        assertThrows(
                RuntimeException.class,
                () -> consume(
                        "data: {\"error\":{\"message\":\"rate limited\"}}\n\n", new StringBuilder(), new ArrayList<>()),
                "内联 error 必须上报而不是当作正常收尾");
    }

    /** usage 会被回调，统计不丢。 */
    @Test
    void usage被回传() {
        String sse = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}\n\ndata: [DONE]\n\n";
        List<Map<String, Object>> usages = new ArrayList<>();
        client().consumeStream(
                        new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                        delta -> {},
                        call -> {},
                        usages::add,
                        null,
                        null,
                        null);

        assertFalse(usages.isEmpty(), "usage 应被回调");
        assertEquals(12, ((Number) usages.get(0).get("prompt_tokens")).intValue());
    }
}
