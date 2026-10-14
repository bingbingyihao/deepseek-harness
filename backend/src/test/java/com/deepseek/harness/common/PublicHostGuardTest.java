package com.deepseek.harness.common;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * SSRF 防护测试：内网 / 回环 / 保留地址必须被拦截，公网地址放行。
 *
 * <p>该实现被图片识别下载与 MCP HTTP 传输共用（见 {@code ImageRecognitionService}、
 * {@code McpSession}），是这两处「服务端代用户发起请求」的唯一地址门控，
 * 一旦退化即成为 SSRF 出口，故单独覆盖。
 */
class PublicHostGuardTest {

    @Test
    void 回环地址被拒绝() {
        assertThrows(
                BizException.class, () -> PublicHostGuard.assertPublicHost(URI.create("http://127.0.0.1/x"), "测试"));
        assertThrows(
                BizException.class, () -> PublicHostGuard.assertPublicHost(URI.create("http://localhost/x"), "测试"));
    }

    @Test
    void 云元数据地址被拒绝() {
        // 169.254.169.254 是各云厂商的实例元数据端点，链路本地地址
        assertThrows(
                BizException.class,
                () -> PublicHostGuard.assertPublicHost(URI.create("http://169.254.169.254/latest/meta-data/"), "测试"));
    }

    @Test
    void 私网地址被拒绝() {
        for (String url :
                new String[] {"http://10.0.0.1/x", "http://192.168.1.1/x", "http://172.16.0.1/x", "http://100.64.0.1/x"
                }) {
            assertThrows(BizException.class, () -> PublicHostGuard.assertPublicHost(URI.create(url), "测试"), url);
        }
    }

    @Test
    void 保留与组播地址被拒绝() {
        for (String url :
                new String[] {"http://0.0.0.0/x", "http://192.0.0.1/x", "http://198.18.0.1/x", "http://240.0.0.1/x"}) {
            assertThrows(BizException.class, () -> PublicHostGuard.assertPublicHost(URI.create(url), "测试"), url);
        }
    }

    @Test
    void 公网地址放行() {
        // 8.8.8.8 为公网 DNS，属确定性公网地址（不发起真实请求，仅做地址判定）
        assertDoesNotThrow(() -> PublicHostGuard.assertPublicHost(URI.create("http://8.8.8.8/x"), "测试"));
    }

    @Test
    void 缺少主机名被拒绝() {
        assertThrows(BizException.class, () -> PublicHostGuard.assertPublicHost(URI.create("http:///x"), "测试"));
    }

    @Test
    void 地址判定覆盖IPv4与IPv6类别() throws Exception {
        assertTrue(PublicHostGuard.isPrivateAddress(InetAddress.getByName("127.0.0.1")), "回环");
        assertTrue(PublicHostGuard.isPrivateAddress(InetAddress.getByName("10.1.2.3")), "私网");
        assertTrue(PublicHostGuard.isPrivateAddress(InetAddress.getByName("169.254.169.254")), "链路本地");
        assertTrue(PublicHostGuard.isPrivateAddress(InetAddress.getByName("::1")), "IPv6 回环");
        assertTrue(PublicHostGuard.isPrivateAddress(InetAddress.getByName("fd00::1")), "IPv6 唯一本地");
        assertFalse(PublicHostGuard.isPrivateAddress(InetAddress.getByName("8.8.8.8")), "公网应放行");
    }
}
