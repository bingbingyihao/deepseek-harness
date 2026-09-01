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

    /** 整体请求超时（秒）。 */
    private int timeoutSeconds = 300;

    /** 是否开启思考模式（thinking）。 */
    private boolean thinkingEnabled = true;
}
