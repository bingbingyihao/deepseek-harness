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

    /**
     * 「请求发出 → 收到响应头」的单次等待超时（秒）。
     *
     * <p>语义要点：OpenAI 兼容的流式接口在<b>受理请求后立刻</b>回响应头，正文随后才逐片流出，
     * 所以这个超时约束的<b>不是</b>模型生成多久（那是 {@link #idleTimeoutSeconds} 的事），
     * 而是「上游有没有受理这次请求」。等待响应头超时几乎总是死连接/中间层挂住，
     * 而非模型在慢慢思考——故不宜设得过大，否则一次故障要白等好几分钟。
     *
     * <p>超时后会自动重连重试（见 {@code DeepSeekClient} 的 {@code HEADER_TIMEOUT_MAX_RETRIES}），
     * 且该阶段累计等待受总预算约束，最坏情况不会把一次对话拖成十几分钟。
     */
    private int timeoutSeconds = 120;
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
