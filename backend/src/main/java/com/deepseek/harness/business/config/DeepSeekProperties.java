package com.deepseek.harness.business.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** DeepSeek API 接入配置（application.yml 中 deepseek.*）。 */
@Data
@Component
@ConfigurationProperties(prefix = "deepseek")
public class DeepSeekProperties {

    /** API 基础地址（OpenAI 兼容格式）。 */
    private String baseUrl = "https://api.deepseek.com";

    /** API Key，建议通过环境变量 DEEPSEEK_API_KEY 注入。 */
    private String apiKey = "";

    /** 默认对话模型。 */
    private String model = "deepseek-v4-flash";

    /** 整体请求超时（秒）：只约束「请求发出 → 收到响应头」这一段。 */
    private int timeoutSeconds = 300;

    /**
     * 读取阶段的空闲超时（秒）：两片流式数据之间超过该时长仍无任何数据，判定上游挂死并中断本轮。
     *
     * <p>与 {@link #timeoutSeconds} 的区别很关键：JDK 的 {@code HttpRequest.timeout} 只覆盖到响应头到达，
     * 响应体读取阶段没有超时——上游只挂不断（连接不关、也不发数据）会让本轮对话永久卡住，
     * 前端一直停在「生成中」。深度思考模型首个 token 可能等待较久，故默认放宽到 120s。
     * 设为 0 或负数表示不启用该看门狗。
     */
    private int idleTimeoutSeconds = 120;

    /** 是否开启思考模式（thinking）。 */
    private boolean thinkingEnabled = true;
}
