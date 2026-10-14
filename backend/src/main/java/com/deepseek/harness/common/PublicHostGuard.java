package com.deepseek.harness.common;

import java.net.InetAddress;
import java.net.URI;
import org.springframework.util.StringUtils;

/**
 * 内网 / 回环 / 保留地址拦截（SSRF 防护）。
 *
 * <p>项目内凡「由用户配置一个 URL、服务端代其发起请求」的入口都应复用本类，
 * 避免各处防护标准不一致：
 * <ul>
 *   <li>图片识别（{@code ImageRecognitionService}）下载远程图片；
 *   <li>MCP Streamable HTTP 传输（{@code McpSession}）访问用户填写的 Server 地址。
 * </ul>
 *
 * <p>判定方式：解析域名拿到<b>全部</b> IP，任一 IP 属于内网范围即拒绝——
 * 这样无法用一个「公网 A 记录 + 内网 A 记录」的双解析域名绕过检查。
 * 注意本检查存在固有的 DNS Rebinding 时间窗（校验与真实连接是两次解析），
 * 因此它是一层纵深防御而非唯一防线。
 */
public final class PublicHostGuard {

    private PublicHostGuard() {}

    /**
     * 校验 URI 的目标主机不是内网/本机/保留地址。
     *
     * @param uri   待校验的目标地址
     * @param label 用于错误信息的业务名称（如「图片 URL」「MCP Server 地址」）
     * @throws BizException 主机名为空、无法解析或解析到内网地址时抛出（HTTP 400）
     */
    public static void assertPublicHost(URI uri, String label) {
        String host = uri.getHost();
        if (!StringUtils.hasText(host)) {
            throw new BizException(400, label + "缺少主机名");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (Exception e) {
            throw new BizException(400, "无法解析" + label + "的主机名: " + host);
        }
        for (InetAddress address : addresses) {
            if (isPrivateAddress(address)) {
                throw new BizException(400, "出于安全考虑，禁止访问内网/本机地址: " + host);
            }
        }
    }

    /** 是否为回环 / 私网 / 链路本地 / 保留地址。 */
    public static boolean isPrivateAddress(InetAddress address) {
        if (address.isLoopbackAddress()
                || address.isAnyLocalAddress()
                || address.isSiteLocalAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] ip = address.getAddress();
        if (ip.length == 4) {
            int first = ip[0] & 0xFF;
            int second = ip[1] & 0xFF;
            // 100.64.0.0/10（运营商级 NAT）、192.0.0.0/24、198.18.0.0/15（基准测试段）
            if (first == 100 && second >= 64 && second <= 127) return true;
            if (first == 192 && second == 0) return true;
            if (first == 198 && (second == 18 || second == 19)) return true;
            if (first >= 240) return true;
            return false;
        }
        // IPv6：唯一本地地址 fc00::/7
        return (ip[0] & 0xFE) == 0xFC;
    }
}
