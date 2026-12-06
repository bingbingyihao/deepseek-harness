package com.deepseek.harness.business.rate;

import com.deepseek.harness.business.config.HarnessProperties;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 取客户端 IP，供按 IP 限流使用。
 *
 * <p><b>这是一个必须踩对的坑</b>：部署在 nginx 后面时 {@code getRemoteAddr()} 永远是
 * nginx 的地址。按它限流的话，所有用户共用一个桶——
 * 攻击者只要打 10 次，就把全站用户一起锁在门外。
 *
 * <p>但 {@code X-Forwarded-For} 是<b>客户端可以随意伪造</b>的，所以不能无条件相信：
 *
 * <ul>
 *   <li>{@code harness.rate-limit.trust-forwarded-for = false}（默认）：
 *       只用 {@code getRemoteAddr()}。安全的一侧——会退化成「共用桶」，
 *       但不会被伪造头绕过。</li>
 *   <li>{@code = true}：取 XFF 的<b>最后一跳</b>。</li>
 * </ul>
 *
 * <p><b>为什么是最后一跳而不是第一个</b>：nginx 用
 * {@code proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for} 时，
 * 是把客户端声称的值<b>追加</b>在真实 IP 之前，即：
 *
 * <pre>X-Forwarded-For: &lt;客户端自己写的&gt;, &lt;nginx 看到的真实 IP&gt;</pre>
 *
 * 取第一个 = 取攻击者自己写的那一个，他每次换个假 IP 就绕过限额了。
 * 取最后一个才是可信反代追加的那一跳。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClientIpResolver {

    private final HarnessProperties props;

    /**
     * 解析客户端 IP。
     *
     * @return 用于限流 key 的 IP 串；永远不为 null（取不到时返回 {@code "unknown"}，
     *         让「取不到 IP」的请求共用一个桶，而不是各自拿到独立的桶而绕过限流）
     */
    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (props.getRateLimit().isTrustForwardedFor()) {
            String forwarded = lastHopOf(request.getHeader("X-Forwarded-For"));
            if (forwarded != null) {
                return forwarded;
            }
            // 打开信任但没有 XFF：回落到 X-Real-IP（同样是 nginx 注入的）
            String realIp = normalize(request.getHeader("X-Real-IP"));
            if (realIp != null) {
                return realIp;
            }
        }
        String remote = normalize(request.getRemoteAddr());
        return remote == null ? "unknown" : remote;
    }

    /**
     * 取 XFF 的最后一跳。
     *
     * <p>返回 {@code null} 表示这个头不可用（缺失或全是空串），由调用方回落。
     */
    static String lastHopOf(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        String[] parts = headerValue.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = normalize(parts[i]);
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 归一化 IP 字面量：去空白、剥端口、去掉 IPv6 的方括号。
     *
     * <p>为什么必须剥端口：{@code 1.2.3.4:5678} 与 {@code 1.2.3.4} 会变成两个不同的 key，
     * 攻击者每次换源端口就能拿到新的桶——**等于限流完全失效**。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty() || "unknown".equalsIgnoreCase(value)) {
            return null;
        }
        if (value.startsWith("[")) {
            // IPv6 字面量：[::1] 或 [::1]:8080
            int end = value.indexOf(']');
            if (end > 0) {
                return value.substring(1, end);
            }
            return null;
        }
        // 裸 IPv6（无方括号）里冒号是地址的一部分，不能当端口分隔符
        int colons = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == ':') {
                colons++;
            }
        }
        if (colons == 1) {
            int idx = value.indexOf(':');
            return value.substring(0, idx);
        }
        return value;
    }
}
