package com.deepseek.harness.business.service;

import com.deepseek.harness.common.BizException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 登录令牌（JWT HS256 的极简实现）——<b>只负责签发与验签</b>，不判断会话是否仍有效。
 *
 * <p><b>为什么不引第三方 JWT 库</b>：本项目只需要「签发 + 校验」两件事，
 * 而 HS256 的实现就是「base64url(header).base64url(payload).HMAC-SHA256」三步，
 * 十几行就能写完，且不引入一个需要长期跟进安全公告的依赖（见 README 的依赖面考量）。
 * 若将来需要 RS256 / 密钥轮换 / 标准 claim 校验，再换库并不难——两者的载荷格式是兼容的。
 *
 * <p><b>职责边界（重要）</b>：本类只回答「这枚令牌是不是我签的、过期没有」，
 * <b>不回答</b>「这枚令牌对应的登录是否仍然有效」。后者由
 * {@code business.session.SessionStore} 负责——令牌载荷里带 {@code sid}，
 * Redis 里查不到该会话即视为已登出/被吊销。分成两层是为了让「验签」保持纯 CPU 操作：
 * 伪造令牌连一次 Redis IO 都消耗不到。
 *
 * <p><b>签名密钥从哪来</b>：见 {@code SessionSecretResolver}——按
 * {@code session-secret} → {@code auth-token} → 数据目录密钥文件 三级回落。
 * 最后一级是<b>持久化</b>的，因此「什么都没配」时重启也不会掉登录
 * （旧实现用进程内随机种子，重启即全员掉线）。
 *
 * <p><b>有效期</b>：默认 7 天（{@code harness.auth-token-ttl-hours}）。
 * 后台管理端与用户端共用同一套令牌，因此调短会同时影响两边。
 */
@Slf4j
@Component
public class TokenService {

    /** JWT 头部（固定值：算法 HS256、类型 JWT）。预编码以免每次签发都做一次 base64。 */
    private static final String HEADER =
            base64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private static final String HMAC_ALG = "HmacSHA256";

    /** 常规会话令牌的作用域：登录后签发，可访问全部接口（后台路径仍需 admin 角色）。 */
    public static final String SCOPE_SESSION = "session";

    /**
     * 下载专用短时效令牌的作用域：<b>只允许访问下载类路径</b>。
     *
     * <p>这类令牌会被拼进 URL（{@code <img src>} 与顶层导航加不上请求头），因此必然会进入
     * 访问日志、浏览器历史与 Referer。若不加作用域限制，这枚「为下载而生」的令牌
     * 就成了一个 60 秒有效的通用令牌——能读到日志的人可以顺手拿它调业务接口。
     */
    public static final String SCOPE_DOWNLOAD = "download";

    private final byte[] signingKey;

    private final long ttlMillis;

    /**
     * @param props 配置
     * @param secretResolver 签名密钥来源（三级回落 + 密钥文件持久化）。
     *     <b>不再自己解析密钥</b>：那样只能在「配置了没有」这两种情况里选，
     *     而我们需要「都没配置时也不掉登录」——那需要把密钥落盘，属于另一件事。
     */
    public TokenService(
            com.deepseek.harness.business.config.HarnessProperties props,
            com.deepseek.harness.business.session.SessionSecretResolver secretResolver) {
        this.signingKey = secretResolver.key();
        long hours = props.getAuthTokenTtlHours() > 0 ? props.getAuthTokenTtlHours() : 168L;
        this.ttlMillis = hours * 3600_000L;
    }

    /** 令牌满值 TTL（毫秒）。会话存储用它设置同一份有效期，两者必须一致。 */
    public long ttlMillis() {
        return ttlMillis;
    }
    /**
     * 签发会话令牌。
     *
     * @param userId 用户 id
     * @param username 登录名（放进载荷便于后台日志排查，但<b>权限判定一律回库查</b>，不信任令牌里的角色）
     * @param tokenVersion 该用户当前的令牌版本（改密后 +1，旧令牌自然失效）
     * @param sid 会话 id：<b>由调用方生成</b>并同时写入 {@code SessionStore}。
     *     令牌里带 sid 是「会话可被撤销」的前提——Redis 里没有该 sid 时令牌立即作废。
     * @return 形如 {@code xxx.yyy.zzz} 的令牌串
     */
    public String issue(Long userId, String username, int tokenVersion, String sid) {
        return issue(userId, username, tokenVersion, ttlMillis, SCOPE_SESSION, sid);
    }

    /** 签发指定有效期的令牌（毫秒）。 */
    private String issue(Long userId, String username, int tokenVersion, long ttlMillis, String scope, String sid) {
        long now = System.currentTimeMillis();
        String payload = String.format(
                "{\"sub\":%d,\"username\":%s,\"tv\":%d,\"scope\":%s,\"sid\":%s,\"iat\":%d,\"exp\":%d}",
                userId,
                jsonString(username),
                tokenVersion,
                jsonString(scope),
                jsonString(sid),
                now / 1000,
                (now + ttlMillis) / 1000);
        String encodedPayload = base64Url(payload.getBytes(StandardCharsets.UTF_8));
        String signingInput = HEADER + "." + encodedPayload;
        return signingInput + "." + base64Url(hmac(signingInput));
    }

    /**
     * 签发一个<b>短时效</b>令牌，专供「浏览器导航式请求」使用。
     *
     * <p>为什么需要它：下载类接口（导出 ZIP、产物下载、图片预览）是浏览器直接发起的
     * 顶层导航或 {@code <img src>} 请求，<b>无法携带自定义请求头</b>
     * （{@code X-Auth-Token} 加不上去），于是这些请求必然 401。
     * 常规做法有两种：
     * <ul>
     *   <li>把长效令牌放进 URL —— 一旦 URL 出现在日志/历史/Referer 里就等于泄露长期凭证；</li>
     *   <li>签发一个几十秒就过期的专用令牌 —— 泄露的窗口极小，且它仍绑定同一份签名与
     *       用户版本校验（改密后立刻失效）。本实现采用这一种。</li>
     * </ul>
     *
     * @param sid 发起人的会话 id。<b>必须沿用</b>，不能为空——否则「登出后 60 秒内的
     *     下载链接仍然可用」，会话撤销就留了个后门。
     * @param seconds 有效期秒数（调用方按「够浏览器发出这一次请求」给值）
     */
    public String issueShortLived(Long userId, String username, int tokenVersion, String sid, long seconds) {
        return issue(userId, username, tokenVersion, Math.max(1, seconds) * 1000L, SCOPE_DOWNLOAD, sid);
    }

    /**
     * 校验令牌并取出载荷。
     *
     * <p>这里<b>只校验签名与有效期</b>，不判断「令牌版本是否仍有效」——
     * 那需要回库查用户，属于调用方（AuthFilter）的职责。分成两步是为了让
     * 「令牌无效」与「口令已变更」能给出不同的提示文案。
     *
     * <p>任何异常（格式错、签名不符、过期、载荷损坏）一律返回 {@code null}，
     * 由调用方统一按「未登录」处理——区分「过期」与「伪造」只会给攻击者更多信息。
     *
     * @return 校验通过时返回载荷，否则 {@code null}
     */
    public Claims verify(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.trim().split("\\.");
        if (parts.length != 3) {
            return null;
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expected = hmac(signingInput);
        byte[] actual = decodeUrlQuietly(parts[2]);
        // 常量时间比较：避免通过响应耗时差异逐字节猜签名
        if (actual == null || !MessageDigest.isEqual(expected, actual)) {
            return null;
        }
        byte[] rawPayload = decodeUrlQuietly(parts[1]);
        if (rawPayload == null) {
            return null;
        }
        String payload = new String(rawPayload, StandardCharsets.UTF_8);
        Long exp = longField(payload, "exp");
        if (exp == null || exp * 1000 < System.currentTimeMillis()) {
            return null;
        }
        Long sub = longField(payload, "sub");
        if (sub == null || sub <= 0) {
            return null;
        }
        Long tv = longField(payload, "tv");
        // 历史令牌没有 scope 字段：按完整会话令牌处理，避免升级瞬间把所有人踢下线。
        String scope = stringField(payload, "scope");
        // 会话 id：升级前签发的老令牌没有这个字段，值为 null。
        // 调用方据此区分「老令牌」与「新令牌」——前者无法在 Redis 里查到会话，
        // 按未登录处理（见 docs/design/session-redis/ 第九节「升级影响」）。
        String sid = stringField(payload, "sid");
        return new Claims(sub, tv == null ? 0 : tv.intValue(), scope == null ? SCOPE_SESSION : scope, sid);
    }

    /**
     * 令牌载荷（校验通过后的有用信息）。
     *
     * @param userId 用户 id
     * @param tokenVersion 签发时的令牌版本（与库里的当前值比对，不一致说明口令已改）
     * @param scope 作用域，见 {@link #SCOPE_SESSION} / {@link #SCOPE_DOWNLOAD}
     * @param sid 会话 id；<b>可能为 null</b>（升级前签发的历史令牌）
     */
    public record Claims(Long userId, int tokenVersion, String scope, String sid) {

        /** 是否为「只能用来看下载类接口」的短时效令牌。 */
        public boolean isDownloadOnly() {
            return SCOPE_DOWNLOAD.equals(scope);
        }

        /**
         * 是否为「没有会话 id 的历史令牌」。
         *
         * <p>这类令牌诞生于本分支之前，Redis 里没有对应会话，因此无法被撤销——
         * 必须按未登录处理，否则「登出即失效」就形同虚设。
         */
        public boolean isLegacyWithoutSession() {
            return sid == null || sid.isBlank();
        }
    }

    /**
     * 从载荷里取字符串字段（同样极简：值由本服务签发，格式可控）。
     *
     * <p>取不到、或不是字符串字面量时返回 {@code null}，由调用方决定默认值。
     */
    private static String stringField(String payload, String name) {
        int idx = payload.indexOf("\"" + name + "\":");
        if (idx < 0) {
            return null;
        }
        int start = idx + name.length() + 3;
        if (start >= payload.length() || payload.charAt(start) != '"') {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start + 1; i < payload.length(); i++) {
            char c = payload.charAt(i);
            if (c == '\\' && i + 1 < payload.length()) {
                sb.append(payload.charAt(++i));
                continue;
            }
            if (c == '"') {
                return sb.toString();
            }
            sb.append(c);
        }
        return null;
    }

    /** 从载荷里取数字字段（极简解析：本服务的载荷由自己签发，格式可控，无需通用 JSON 解析器）。 */
    private static Long longField(String payload, String name) {
        String needle = "\"" + name + "\":";
        int idx = payload.indexOf(needle);
        if (idx < 0) {
            return null;
        }
        int start = idx + needle.length();
        int end = start;
        while (end < payload.length() && (Character.isDigit(payload.charAt(end)) || payload.charAt(end) == '-')) {
            end++;
        }
        if (end == start) {
            return null;
        }
        try {
            return Long.parseLong(payload.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private byte[] hmac(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALG));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new BizException(500, "签发登录令牌失败");
        }
    }

    private static String base64Url(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static byte[] decodeUrlQuietly(String value) {
        try {
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 把字符串转义成 JSON 字符串字面量（登录名可能含引号/反斜杠）。 */
    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
