package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.VisionConfig;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 图片识别的健壮性测试：失败重试 + 错误文案可诊断性。
 *
 * <h2>为什么要测这一层</h2>
 *
 * <p>用户实际遇到的「图片识别跑了二十秒左右就失败」绝大多数不是超时，而是
 * <b>上游临时失败</b>：429 限流、502/504 网关抖动、连接被重置。
 * 对话侧有 {@code DeepSeekClient} 的 3 次尝试兜着，图片识别此前<b>一枪打死</b>——
 * 一次抖动就等于整次识别失败。
 *
 * <p>因此这里钉住三条：
 * <ol>
 *   <li>可重试状态（429/5xx）会重试，且最终成功；</li>
 *   <li>不可重试状态（400/401）<b>不</b>重试，避免让用户白等；</li>
 *   <li>错误文案里带 HTTP 状态码与模型名（否则定位不到「是哪家模型拒的」）。</li>
 * </ol>
 *
 * <p>用 JDK 自带的 {@link HttpServer} 起本地桩，不依赖外网。
 */
class ImageRecognitionServiceRetryTest {

    private static final String TINY_PNG_DATA_URL =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==";

    /** 起一个本地桩端点：按 responder 返回状态码与响应体，并记录被调用次数。 */
    private HttpServer stub(AtomicInteger calls, Responder responder) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 注意：baseUrl 带 /v1，最终请求路径是 /v1/chat/completions，
        // 因此 context 必须写全路径（只写 /chat/completions 会拿到 404）
        server.createContext("/v1/chat/completions", exchange -> {
            int n = calls.incrementAndGet();
            // 请求体必须读完，否则客户端可能拿到连接重置而不是我们想模拟的状态码
            exchange.getRequestBody().readAllBytes();
            int status = responder.status(n);
            byte[] body = responder.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    /** 桩端点的响应策略：按第几次调用决定状态码与响应体。 */
    private interface Responder {
        int status(int callNo);

        String body();
    }

    private static final String OK_BODY =
            "{\"choices\":[{\"message\":{\"content\":\"识别结果\"}}],\"usage\":{\"total_tokens\":12}}";

    private static final String ERROR_BODY = "{\"error\":{\"message\":\"rate limit exceeded\"}}";

    private ImageRecognitionService service(int port) {
        VisionConfig config = new VisionConfig();
        config.setEnabled(1);
        config.setBaseUrl("http://127.0.0.1:" + port + "/v1");
        config.setApiKey("test-key");
        config.setModel("qwen-vl-max");
        config.setMaxImageMb(10);
        config.setMaxImages(6);
        config.setTimeoutSeconds(10);
        config.setAllowRemote(0);

        VisionConfigService visionConfigService = mock(VisionConfigService.class);
        // 用例里会带 userId 调用（真实链路就是按用户读配置），因此按任意入参打桩
        when(visionConfigService.load(org.mockito.ArgumentMatchers.any())).thenReturn(config);

        HarnessProperties props = new HarnessProperties();
        // 桩端点在 127.0.0.1：默认白名单已放行本机端点
        ImageRecognitionService svc = new ImageRecognitionService(
                new ObjectMapper(),
                visionConfigService,
                mock(ProviderService.class),
                mock(ObjectStorageService.class),
                new DeepSeekProperties(),
                props);
        // @PostConstruct 在单测里不会自动跑：手工初始化 HttpClient
        // （否则 httpClient 为 null，一调 send 就 NPE）
        svc.initHttpClient();
        return svc;
    }

    private ImageRecognitionService.Recognition recognize(ImageRecognitionService service) {
        return service.recognize(List.of(TINY_PNG_DATA_URL), null, "auto", new ToolContext(null, 1L, null, null, 1L));
    }

    @Test
    @DisplayName("首次 429 时重试，第二次成功（对应「抖一下就整次失败」）")
    void 可重试状态会重试() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = stub(calls, new Responder() {
            @Override
            public int status(int callNo) {
                return callNo == 1 ? 429 : 200;
            }

            @Override
            public String body() {
                return calls.get() == 1 ? ERROR_BODY : OK_BODY;
            }
        });
        try {
            var result = recognize(service(server.getAddress().getPort()));
            assertEquals("识别结果", result.text());
            assertEquals(2, calls.get(), "首次 429 后应重试一次并成功");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("401/400 这类重试也不会好的状态不重试（避免让用户白等一轮）")
    void 不可重试状态不重试() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = stub(calls, new Responder() {
            @Override
            public int status(int callNo) {
                return 401;
            }

            @Override
            public String body() {
                return ERROR_BODY;
            }
        });
        try {
            BizException e = assertThrows(
                    BizException.class,
                    () -> recognize(service(server.getAddress().getPort())));
            assertEquals(1, calls.get(), "401 不该重试（重试必然同样失败，只会让用户多等）");
            assertTrue(e.getMessage().contains("401"), "错误文案应带 HTTP 状态码: " + e.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("重试用尽后仍失败：报错误码 + 模型名，便于定位是哪家模型拒的")
    void 重试用尽后报可诊断错误() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = stub(calls, new Responder() {
            @Override
            public int status(int callNo) {
                return 503;
            }

            @Override
            public String body() {
                return ERROR_BODY;
            }
        });
        try {
            BizException e = assertThrows(
                    BizException.class,
                    () -> recognize(service(server.getAddress().getPort())));
            assertEquals(2, calls.get(), "可重试状态应尝试到上限（2 次）");
            String msg = e.getMessage();
            assertTrue(msg.contains("503"), "错误文案应带 HTTP 状态码: " + msg);
            assertTrue(msg.contains("qwen-vl-max"), "错误文案应带模型名（定位是哪家模型拒的）: " + msg);
            assertTrue(msg.contains("rate limit exceeded"), "上游原始错误信息应保留: " + msg);
        } finally {
            server.stop(0);
        }
    }

    /**
     * 大图会被缩小后再发送（请求体内联体积是 400/413 的主要来源）。
     *
     * <p>直接驱动 {@code shrinkIfNeeded}（私有方法，用反射）—— 走完整链路要起桩端点、
     * 还得造一张真的大图，而这里要断言的恰恰只是「缩了没有、缩到多大」。
     */
    @Test
    @DisplayName("超过最长边上限的图会被等比缩小后再发送")
    void 大图会被缩小() throws Exception {
        // 造一张 3000x1500 的图（最长边 3000 > MAX_SEND_EDGE_PX=2048），
        // 且 base64 超过 2MB 的「先看大小」阈值，确保进入缩小逻辑
        java.awt.image.BufferedImage src =
                new java.awt.image.BufferedImage(3000, 1500, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = src.createGraphics();
        try {
            // 画满噪声纹理，保证 PNG 压不小（纯色图会被压到几百 KB，走不到缩小分支）
            java.util.Random rnd = new java.util.Random(42);
            for (int y = 0; y < 1500; y++) {
                for (int x = 0; x < 3000; x++) {
                    src.setRGB(x, y, rnd.nextInt(0xFFFFFF));
                }
            }
        } finally {
            g.dispose();
        }
        java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(src, "png", png);
        String dataUrl =
                "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png.toByteArray());

        ImageRecognitionService svc = service(1); // 端口用不到：本用例不发请求
        java.lang.reflect.Method m =
                ImageRecognitionService.class.getDeclaredMethod("shrinkIfNeeded", imagePayloadClass());
        m.setAccessible(true);
        Object out = m.invoke(svc, newImagePayload(dataUrl));

        String outUrl = (String) out.getClass().getDeclaredMethod("dataUrl").invoke(out);
        int[] size = sizeOfBase64(outUrl);
        assertTrue(Math.max(size[0], size[1]) <= 2048, "最长边应被缩到 2048 以内，实际 " + size[0] + "x" + size[1]);
        // 等比：3000x1500 → 2048x1024
        assertEquals(2048, size[0], "宽应等比缩到 2048");
        assertEquals(1024, size[1], "高应等比缩到 1024");
    }

    /** ImagePayload 是 private record，反射构造它。 */
    private Object newImagePayload(String dataUrl) throws Exception {
        var ctor = imagePayloadClass().getDeclaredConstructor(String.class, String.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(dataUrl, "big.png", (long) dataUrl.length());
    }

    /** 取私有 record 类型（缩图方法的入参与返回值都是它）。 */
    private Class<?> imagePayloadClass() throws Exception {
        return Class.forName("com.deepseek.harness.business.service.ImageRecognitionService$ImagePayload");
    }

    /** 从 data URL 里读回图片尺寸（用 ImageIO 的 reader，不整图解码）。 */
    private int[] sizeOfBase64(String dataUrl) throws Exception {
        String base64 = dataUrl.substring(dataUrl.indexOf(',') + 1);
        byte[] raw = java.util.Base64.getDecoder().decode(base64);
        try (javax.imageio.stream.ImageInputStream in =
                javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(raw))) {
            var readers = javax.imageio.ImageIO.getImageReaders(in);
            var reader = readers.next();
            try {
                reader.setInput(in, true, true);
                return new int[] {reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        }
    }
}
