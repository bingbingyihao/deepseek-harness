package com.deepseek.harness.business.rate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.deepseek.harness.business.config.HarnessProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 客户端 IP 解析测试。
 *
 * <p>这是「按 IP 限流」的地基，两个方向的错误都很严重：
 *
 * <ul>
 *   <li><b>漏剥端口</b>：{@code 1.2.3.4:5678} 与 {@code 1.2.3.4} 变成两个 key，
 *       攻击者每次换源端口就拿到一个新桶——限流完全失效；</li>
 *   <li><b>取 XFF 第一跳</b>：那是客户端自己写的，每次换个假 IP 同样绕过限额。</li>
 * </ul>
 */
class ClientIpResolverTest {

    private ClientIpResolver resolver(boolean trustForwardedFor) {
        HarnessProperties props = new HarnessProperties();
        props.getRateLimit().setTrustForwardedFor(trustForwardedFor);
        return new ClientIpResolver(props);
    }

    private MockHttpServletRequest request(String remoteAddr) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        req.setRemoteAddr(remoteAddr);
        return req;
    }

    /** 默认不信任 XFF：即使带了也不看，避免客户端伪造。 */
    @Test
    void 不信任XFF时忽略该头() {
        MockHttpServletRequest req = request("127.0.0.1");
        req.addHeader("X-Forwarded-For", "1.2.3.4");
        assertEquals("127.0.0.1", resolver(false).resolve(req));
    }

    /**
     * 信任 XFF 时取<b>最后一跳</b>。
     *
     * <p>nginx 用 {@code $proxy_add_x_forwarded_for} 是把客户端声称的值追加在前面，
     * 所以第一个是攻击者可任意伪造的，最后一个才是可信反代看到的真实地址。
     */
    @Test
    void 信任XFF时取最后一跳() {
        MockHttpServletRequest req = request("127.0.0.1");
        req.addHeader("X-Forwarded-For", "9.9.9.9, 1.2.3.4");
        assertEquals("1.2.3.4", resolver(true).resolve(req));
    }

    /** 攻击者在最前面塞假 IP 无效：取的是最后一跳。 */
    @Test
    void 伪造前缀无效() {
        MockHttpServletRequest req = request("127.0.0.1");
        req.addHeader("X-Forwarded-For", "8.8.8.8, 7.7.7.7, 6.6.6.6, 真实IP不能含空格".replace("真实IP不能含空格", "5.5.5.5"));
        assertEquals("5.5.5.5", resolver(true).resolve(req));
    }

    /** 信任 XFF 但头不存在时回落到 X-Real-IP。 */
    @Test
    void 回落XRealIP() {
        MockHttpServletRequest req = request("127.0.0.1");
        req.addHeader("X-Real-IP", "2.3.4.5");
        assertEquals("2.3.4.5", resolver(true).resolve(req));
    }

    /** 都没有时回落 getRemoteAddr。 */
    @Test
    void 都缺失时回落RemoteAddr() {
        assertEquals("127.0.0.1", resolver(true).resolve(request("127.0.0.1")));
    }

    /**
     * 必须剥掉端口。
     *
     * <p>不剥的话攻击者换源端口就能拿到新桶，限流形同虚设。
     */
    @Test
    void 剥掉IPv4端口() {
        assertEquals("1.2.3.4", ClientIpResolver.normalize("1.2.3.4:5678"));
        assertEquals("1.2.3.4", ClientIpResolver.normalize(" 1.2.3.4 "));
    }

    @Test
    void 处理IPv6方括号形式() {
        assertEquals("::1", ClientIpResolver.normalize("[::1]"));
        assertEquals("::1", ClientIpResolver.normalize("[::1]:8080"));
        assertEquals("2001:db8::1", ClientIpResolver.normalize("[2001:db8::1]:443"));
    }

    /** 裸 IPv6（无方括号）里的冒号是地址的一部分，不能被当端口剥掉。 */
    @Test
    void 裸IPv6不剥冒号() {
        assertEquals("2001:db8::1", ClientIpResolver.normalize("2001:db8::1"));
        assertEquals("::1", ClientIpResolver.normalize("::1"));
    }

    @Test
    void 无效值返回null() {
        assertNull(ClientIpResolver.normalize(null));
        assertNull(ClientIpResolver.normalize(""));
        assertNull(ClientIpResolver.normalize("   "));
        assertNull(ClientIpResolver.normalize("unknown"));
        assertNull(ClientIpResolver.normalize("UNKNOWN"));
    }

    /** XFF 里夹杂空项时应跳过，取最后一个有效项。 */
    @Test
    void 跳过XFF中的空项() {
        assertEquals("1.2.3.4", ClientIpResolver.lastHopOf("9.9.9.9, , 1.2.3.4"));
        assertEquals("1.2.3.4", ClientIpResolver.lastHopOf("1.2.3.4,"));
        assertNull(ClientIpResolver.lastHopOf(""));
        assertNull(ClientIpResolver.lastHopOf(null));
    }

    /** 取不到任何 IP 时返回 unknown：让这类请求共用一个桶，而不是各自拿到独立桶绕过限流。 */
    @Test
    void 取不到IP时返回unknown() {
        assertEquals("unknown", resolver(false).resolve(null));
        MockHttpServletRequest req = request("");
        assertEquals("unknown", resolver(false).resolve(req));
    }
}
