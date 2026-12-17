package com.deepseek.harness;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** DeepSeek Harness 后端服务入口。 */
@SpringBootApplication
@MapperScan("com.deepseek.harness.business.dao")
@EnableScheduling
public class DeepseekHarnessApplication {

    /**
     * 是否跳过模型 API / 图片识别的 TLS 证书校验（环境变量，默认 false）。
     *
     * <p>取值用环境变量而非配置文件：它要在 Spring 启动**之前**生效，
     * 那时配置还没加载。与 {@code harness.llm-insecure-skip-verify} 是同一语义。
     */
    private static final String ENV_INSECURE_SKIP_VERIFY = "HARNESS_LLM_INSECURE_SKIP_VERIFY";

    /**
     * 关闭 JDK HttpClient 的主机名校验。
     *
     * <p><b>为什么必须在 main 的第一行做</b>（实测踩出来的）：
     * 这个系统属性只在 {@code java.net.http.HttpClient} 类初始化时读取一次。
     * 一旦 HttpClient 已被任何代码创建过（Spring 启动过程里很常见），
     * 之后再设置就完全无效，仍会报：
     * <pre>
     *   No subject alternative names matching IP address 177.255.255.1 found
     * </pre>
     * 因此不能放在 @PostConstruct 或配置类里，只能在进程启动最早期设置。
     *
     * <p>它不是万能开关：只解决「证书里的域名/IP 与目标不匹配」，
     * 证书本身不被信任还需要 TrustManager 放行（见 {@code common/InsecureTls}）。
     */
    private static void disableHttpClientHostnameVerificationIfRequested() {
        String v = System.getenv(ENV_INSECURE_SKIP_VERIFY);
        if (v != null && ("true".equalsIgnoreCase(v.trim()) || "1".equals(v.trim()))) {
            System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");
        }
    }

    public static void main(String[] args) {
        disableHttpClientHostnameVerificationIfRequested();
        SpringApplication.run(DeepseekHarnessApplication.class, args);
    }
}
