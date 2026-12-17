package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link DeepSeekClient#streamChat} 的端到端回归测试：用真实的 JDK HttpClient 打一个本地
 * {@link HttpServer}，走完整调用路径（建请求 → 重试循环 → 看门狗 → 消费响应流）。
 *
 * <p>存在的理由：{@code DeepSeekClientStreamOutcomeTest} 直接调用包内可见的 {@code consumeStream}，
 * 绕过了 {@code streamChat} 本身。曾因此漏掉一个致命缺陷——{@code streamChat} 中残留了一份与
 * {@code consumeStream} 重复的读流循环，它用 try-with-resources 关闭了响应流，随后 {@code consumeStream}
 * 再去读同一个已关闭的流，导致**每次对话都在读完第一遍后立刻抛「读取模型流失败: closed」**，
 * 而当时全部单测仍然是绿的。本测试专门覆盖这段「调用方」代码，防止此类问题重现。
 */
class DeepSeekClientStreamChatE2ETest {

    private HttpServer server;

    /** 个别用例额外起的服务器（如「首个请求挂住」），统一在 tearDown 释放。 */
    private HttpServer extraServer;

    private String baseUrl;

    private final AtomicInteger requestCount = new AtomicInteger();

    /** 按请求次数返回不同响应：用于验证重试行为。 */
    private int[] statusSequence = {200};

    private String responseBody = "";

    @BeforeEach
    void setUp() throws Exception {
        // 端口 0 = 由系统分配空闲端口，避免测试之间抢占
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int call = requestCount.getAndIncrement();
            int status = statusSequence[Math.min(call, statusSequence.length - 1)];
            byte[] payload = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            if (status != 200) {
                exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
                if (payload.length > 0) {
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(payload);
                    }
                }
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 首个请求故意不回响应头、后续请求正常响应。
     *
     * <p>用于验证「等待响应头超时 → 自动重连重试」：默认执行器是串行派发，被拖住的请求会挡住
     * 后续请求，故换成线程池，保证重连的第二个请求能被独立处理。
     */
    private String startFirstRequestHangingServer(int hangRequests, String normalBody) throws Exception {
        HttpServer hanging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hanging.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        extraServer = hanging;
        AtomicInteger seen = new AtomicInteger();
        hanging.createContext("/chat/completions", exchange -> {
            int call = seen.getAndIncrement();
            if (call < hangRequests) {
                // 第一次请求：只挂住，不发响应头也不关闭（模拟死连接/中间层挂住）
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
                return;
            }
            byte[] payload = normalBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
            exchange.close();
        });
        hanging.start();
        return "http://127.0.0.1:" + hanging.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (extraServer != null) {
            extraServer.stop(0);
            extraServer = null;
        }
    }

    private DeepSeekClient.Endpoint endpoint(int idleTimeoutSeconds) {
        return new DeepSeekClient.Endpoint(baseUrl, "test-key", "test-model", false, 30, idleTimeoutSeconds);
    }

    private DeepSeekClient.StreamOutcome call(
            int idleTimeoutSeconds, StringBuilder text, List<DeepSeekClient.ToolCallRef> calls) {
        return newClient(new ObjectMapper())
                .streamChat(
                        endpoint(idleTimeoutSeconds),
                        List.of(Map.of("role", "user", "content", "hi")),
                        List.of(),
                        delta -> {
                            if (delta.content() != null) {
                                text.append(delta.content());
                            }
                        },
                        calls::add,
                        null,
                        null);
    }

    /**
     * 核心回归：一次正常的流式对话必须能完整读完并正常收尾。
     *
     * <p>修复前这里会抛 {@code BizException: 读取模型流失败: closed}——响应流被重复消费的那份循环
     * 提前关闭，第二次读取立即失败。因此本用例是「对话一调用就报错」的直接守卫。
     */
    @Test
    void 正常流式对话可完整读取且只消费一次() {
        responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"，世界\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        StringBuilder text = new StringBuilder();
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();

        DeepSeekClient.StreamOutcome outcome = call(60, text, calls);

        assertEquals("你好，世界", text.toString(), "正文应完整拼接（不得因流被提前关闭而丢失或报错）");
        assertFalse(outcome.interrupted(), "带 [DONE] 的正常流不应判定为断流");
        assertEquals("stop", outcome.finishReason());
        assertEquals(1, requestCount.get(), "正常一次调用不应重试");
    }

    /** 收起尾时应正常下发累积的工具调用（同样经过完整调用路径）。 */
    @Test
    void 工具调用经完整路径可正常下发() {
        responseBody = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"\\\"a.txt\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();

        call(60, new StringBuilder(), calls);

        assertEquals(1, calls.size(), "应下发一个累积完成的工具调用");
        assertEquals("read_file", calls.get(0).name());
        assertEquals("{\"path\":\"a.txt\"}", calls.get(0).arguments());
    }

    /** 上游无结束信号即关闭连接：判定为断流，且保留已收到内容、不抛错。 */
    @Test
    void 静默断流经完整路径判定为断流() {
        responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"说到一半\"}}]}\n\n";
        StringBuilder text = new StringBuilder();

        DeepSeekClient.StreamOutcome outcome = call(60, text, new ArrayList<>());

        assertEquals("说到一半", text.toString(), "已收到的内容应保留");
        assertTrue(outcome.interrupted(), "缺少结束信号必须判定为断流");
    }

    /** 429 应自动退避重试并最终成功：证明重试发生在真实请求路径上。 */
    @Test
    void 限流后重试可成功() {
        statusSequence = new int[] {429, 200};
        responseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"重试成功\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        StringBuilder text = new StringBuilder();

        DeepSeekClient.StreamOutcome outcome = call(60, text, new ArrayList<>());

        assertEquals("重试成功", text.toString());
        assertFalse(outcome.interrupted());
        assertEquals(2, requestCount.get(), "首次 429 后应重试一次");
    }

    /** 401 属不可重试状态：应立即失败且错误文案指明鉴权问题，不做无谓重试。 */
    @Test
    void 鉴权失败不重试且给出可读提示() {
        statusSequence = new int[] {401};
        responseBody = "{\"error\":{\"message\":\"invalid api key\"}}";

        BizException e = assertThrows(BizException.class, () -> call(60, new StringBuilder(), new ArrayList<>()));

        assertTrue(e.getMessage().contains("401"), "错误文案应含状态码，实际: " + e.getMessage());
        assertTrue(e.getMessage().contains("API Key"), "应提示检查 API Key，实际: " + e.getMessage());
        assertEquals(1, requestCount.get(), "401 不应重试");
    }

    /**
     * 上游「只挂不断」（响应头已到达但迟迟不发数据）：空闲看门狗应中断本轮并给出明确结论，
     * 而不是永久挂住。这里服务端返回 200 与空体后关闭，配合极小空闲阈值触发看门狗路径。
     */
    @Test
    void 上游无数据时看门狗中断本轮() throws Exception {
        HttpServer hanging = null;
        try {
            hanging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            HttpServer finalHanging = hanging;
            hanging.createContext("/chat/completions", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 1024); // 承诺 1024 字节，但一个字节都不写
                // 不关闭连接、不写数据，模拟「只挂不断」
            });
            hanging.start();
            String hangUrl = "http://127.0.0.1:" + finalHanging.getAddress().getPort();
            DeepSeekClient.Endpoint ep = new DeepSeekClient.Endpoint(hangUrl, "k", "m", false, 30, 1);
            DeepSeekClient client = newClient(new ObjectMapper());

            long start = System.currentTimeMillis();
            BizException e = assertThrows(
                    BizException.class,
                    () -> client.streamChat(
                            ep,
                            List.of(Map.of("role", "user", "content", "hi")),
                            List.of(),
                            delta -> {},
                            call -> {},
                            null,
                            null));
            long elapsed = System.currentTimeMillis() - start;

            assertTrue(e.getMessage().contains("未收到任何数据"), "应给出空闲超时的可读结论，实际: " + e.getMessage());
            assertTrue(elapsed < 20_000, "应在空闲阈值附近中断，而不是永久挂住，实际 " + elapsed + "ms");
        } finally {
            if (hanging != null) {
                hanging.stop(0);
            }
        }
    }

    /**
     * 等待响应头超时后应自动重连重试，而不是直接把本轮判死。
     *
     * <p>现实成因：连接池里的死连接被网关静默半关闭，请求发出去后既没有响应头、也没有 RST，
     * 只有等到 {@code HttpRequest.timeout} 才报错。此时上游根本没受理请求（不会有任何 token
     * 产出、不会计费），换一条连接重连通常立刻成功——此前这里直接抛错，用户看到的就是「莫名中断」。
     */
    @Test
    void 等待响应头超时后重连重试可成功() throws Exception {
        String normalBody = "data: {\"choices\":[{\"delta\":{\"content\":\"重连成功\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        String hangUrl = startFirstRequestHangingServer(1, normalBody);
        // 单次等响应头 1s：第一个请求必然超时，第二个请求应立即成功
        DeepSeekClient.Endpoint ep = new DeepSeekClient.Endpoint(hangUrl, "k", "m", false, 1, 60);
        StringBuilder text = new StringBuilder();
        List<String> notices = new ArrayList<>();

        DeepSeekClient.StreamOutcome outcome = newClient(new ObjectMapper())
                .streamChat(
                        ep,
                        List.of(Map.of("role", "user", "content", "hi")),
                        List.of(),
                        delta -> {
                            if (delta.content() != null) {
                                text.append(delta.content());
                            }
                        },
                        call -> {},
                        null,
                        notices::add,
                        null);

        assertEquals("重连成功", text.toString(), "重连后的响应应被正常读取");
        assertFalse(outcome.interrupted(), "重连成功的一轮不应判定为断流");
        assertFalse(notices.isEmpty(), "重试时应向用户下发提示，避免界面看起来像卡住");
    }

    /** 构造被测客户端：补安全配置参数，并手动触发 @PostConstruct 初始化。 */
    private static DeepSeekClient newClient(ObjectMapper mapper) {
        DeepSeekClient c = new DeepSeekClient(mapper, new HarnessProperties());
        c.initHttpClient();
        return c;
    }
}
