package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.VisionConfig;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 图片识别端点的 SSRF 防护测试（对应评测报告 P1-1）。
 *
 * <p>「设置-图片识别」的 baseUrl 由用户填写且运行期可改，此前直接用于出站请求而没有任何主机校验，
 * 成为服务端 SSRF 出口（可探测内网端口、访问内网 HTTP 服务）。现在每次调用模型前都复用
 * {@link com.deepseek.harness.common.PublicHostGuard} 校验，并支持 {@code harness.vision-allowed-hosts}
 * 白名单放行本机端点（本地 Ollama 等 OpenAI 兼容端点是常见用法）。
 *
 * <p>本测试不发起真实网络请求：命中校验时会在构建请求阶段直接抛错，正是要断言的时机。
 */
class ImageRecognitionServiceEndpointTest {

    private static final String TINY_PNG_DATA_URL =
            "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==";

    private VisionConfigService visionConfigService(String baseUrl) {
        VisionConfigService service = mock(VisionConfigService.class);
        VisionConfig config = new VisionConfig();
        config.setEnabled(1);
        config.setBaseUrl(baseUrl);
        config.setApiKey("test-key");
        config.setModel("qwen-vl-max");
        config.setMaxImageMb(10);
        config.setMaxImages(6);
        config.setTimeoutSeconds(5);
        config.setAllowRemote(0);
        when(service.load(null)).thenReturn(config);
        return service;
    }

    private ImageRecognitionService service(String baseUrl, HarnessProperties harnessProps) {
        return new ImageRecognitionService(
                new ObjectMapper(),
                visionConfigService(baseUrl),
                mock(ProviderService.class),
                mock(ObjectStorageService.class),
                new DeepSeekProperties(),
                harnessProps);
    }

    private void recognize(ImageRecognitionService service) {
        service.recognize(List.of(TINY_PNG_DATA_URL), null, "auto", null);
    }

    /** 指向云元数据地址的内网端点必须被拒绝（典型 SSRF 目标）。 */
    @Test
    void 内网端点被拒绝() {
        ImageRecognitionService service = service("http://169.254.169.254/latest", new HarnessProperties());
        BizException e = assertThrows(BizException.class, () -> recognize(service));
        assertTrue(e.getMessage().contains("禁止访问内网"), e.getMessage());
    }

    /** 私网地址同样被拒绝。 */
    @Test
    void 私网端点被拒绝() {
        ImageRecognitionService service = service("http://10.0.0.5/v1", new HarnessProperties());
        assertThrows(BizException.class, () -> recognize(service));
    }

    /**
     * 拦截必须报 400（用户配置问题）而不是 500（服务端故障）。
     *
     * <p>此前地址校验抛出的 BizException 会被构造请求的宽泛 catch 包装成 500，
     * 让「填错地址」看起来像「后端崩了」，前端提示与排查方向都会跑偏。
     */
    @Test
    void 拦截以用户错误返回而非服务端故障() {
        ImageRecognitionService service = service("http://192.168.1.1/v1", new HarnessProperties());
        BizException e = assertThrows(BizException.class, () -> recognize(service));
        assertEquals(400, e.getCode(), "SSRF 拦截应作为参数错误(400)返回，实际: " + e.getCode());
    }

    /** 默认白名单放行本机端点（本地 Ollama / LM Studio 场景），不应被 SSRF 规则误伤。 */
    @Test
    void 默认放行本机端点() {
        ImageRecognitionService service = service("http://127.0.0.1:11434/v1", new HarnessProperties());
        // 放行后请求会真实发出并因连不上而失败（502 类错误），关键是不能再报「禁止访问内网」
        try {
            recognize(service);
        } catch (BizException e) {
            assertTrue(!e.getMessage().contains("禁止访问内网"), "本机端点不应被 SSRF 规则拦截: " + e.getMessage());
        } catch (Exception ignored) {
            // 其它运行时异常与本次校验无关
        }
    }

    /** 用户显式加入白名单的内网端点应放行（按主机名精确匹配）。 */
    @Test
    void 白名单内的内网端点放行() {
        HarnessProperties props = new HarnessProperties();
        props.setVisionAllowedHosts(List.of("10.0.0.5"));
        ImageRecognitionService service = service("http://10.0.0.5/v1", props);
        try {
            recognize(service);
        } catch (BizException e) {
            assertTrue(!e.getMessage().contains("禁止访问内网"), "白名单主机不应被拦截: " + e.getMessage());
        } catch (Exception ignored) {
            // 连接失败等与校验无关
        }
    }

    /** 非 http/https 协议被拒绝。 */
    @Test
    void 非HTTP协议被拒绝() {
        ImageRecognitionService service = service("ftp://example.com/v1", new HarnessProperties());
        BizException e = assertThrows(BizException.class, () -> recognize(service));
        assertTrue(e.getMessage().contains("仅支持 http/https"), e.getMessage());
    }
}
