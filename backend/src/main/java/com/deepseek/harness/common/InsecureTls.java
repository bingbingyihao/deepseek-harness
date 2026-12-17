package com.deepseek.harness.common;

import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import lombok.extern.slf4j.Slf4j;

/**
 * 出站 HTTPS 客户端（模型 API / 图片识别）的 TLS 配置工具。
 *
 * <p><b>为什么需要它</b>：内网自建的 OpenAI 兼容端点（vLLM、Ollama、各类网关）
 * 常用自签证书，甚至直接用「IP + HTTPS」。Java 默认会校验证书链与主机名，
 * 于是报：
 * <pre>
 *   No subject alternative names matching IP address 177.255.255.1 found
 * </pre>
 * 这类错误信息完全指不到「证书问题」上，排查成本很高。
 *
 * <p>因此提供一个显式开关 {@code HARNESS_LLM_INSECURE_SKIP_VERIFY=true}，
 * 关闭后模型调用与图片识别都会跳过证书校验。
 *
 * <p><b>安全边界</b>：开启后无法防御中间人攻击，仅应在「目标是你自己掌控的内网服务」
 * 时使用。所以默认关闭，并且每次启用都会打一条 WARN，避免「开了却不知道」。
 */
@Slf4j
public final class InsecureTls {

    private InsecureTls() {}

    /**
     * 让 {@code builder} 信任所有证书，并关闭主机名校验。
     *
     * <p><b>为什么必须设系统属性</b>（这是实测踩出来的关键点）：
     * JDK 的 {@code HttpClient} 在内部会**强制**把
     * {@code SSLParameters.endpointIdentificationAlgorithm} 设成 {@code "HTTPS"}，
     * 因此只调 {@code builder.sslParameters(...setEndpointIdentificationAlgorithm(null))}
     * 是无效的 —— 仍会报
     * {@code No subject alternative names matching IP address x.x.x.x found}。
     *
     * <p>真正生效的是系统属性 {@code jdk.internal.httpclient.disableHostnameVerification}，
     * 但它**只在 HttpClient 类初始化时读取一次**。所以必须：
     * <ol>
     *   <li>在创建任何 HttpClient 之前设置（本方法在 @PostConstruct 里调用，满足）；</li>
     *   <li>同时保留 sslContext(TrustAll)，否则证书链校验仍会失败。</li>
     * </ol>
     *
     * <p>两种手段缺一不可：TrustAll 解决「证书不被信任」，
     * 系统属性解决「证书里的域名/IP 与目标不匹配」。
     *
     * @param builder 待配置的 HttpClient.Builder
     * @param label   日志标识（如「模型 API」「图片识别」），便于定位是哪条链路
     */
    public static void applyTrustAll(java.net.http.HttpClient.Builder builder, String label) {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {new TrustAllManager()}, new SecureRandom());
            builder.sslContext(ctx);

            // 这一行是「跳过主机名校验」真正生效的关键。
            // JDK 只在 HttpClient 类初始化时读一次，必须在它被首次使用前设置。
            System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");

            // 仍保留 SSLParameters 设置：对部分 JDK 版本/其他 HTTP 客户端实现有兜底作用
            SSLParameters params = new SSLParameters();
            params.setEndpointIdentificationAlgorithm(null);
            builder.sslParameters(params);

            log.warn("[安全] 已关闭{}的 TLS 证书校验（HARNESS_LLM_INSECURE_SKIP_VERIFY=true）。" + "仅应在目标是你自己掌控的内网服务时使用。", label);
        } catch (Exception e) {
            log.error("配置「跳过{}证书校验」失败，继续使用严格校验: {}", label, e.getMessage());
        }
    }

    /** 信任所有证书的 TrustManager（仅在显式开启 skip-verify 时使用）。 */
    private static final class TrustAllManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // 显式跳过：用户已声明信任该端点
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // 显式跳过：用户已声明信任该端点
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
