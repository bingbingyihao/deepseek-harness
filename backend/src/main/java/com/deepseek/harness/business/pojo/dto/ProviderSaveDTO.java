package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/**
 * 模型提供商新增/更新请求体。
 *
 * <p>更新语义：缺省字段保持原值；apiKey 非空视为「重填新 Key」，
 * clearApiKey=true 视为「清空已保存的 Key」（与“留空不变”区分）。
 */
@Data
public class ProviderSaveDTO {

    /** 内置预设 key（deepseek/openai/...）或 custom。 */
    private String providerKey;

    /** 展示名称。 */
    private String name;

    /** OpenAI 兼容接口地址。 */
    private String baseUrl;

    /** API Key（可选；更新时非空表示覆盖，空且 clearApiKey=true 表示清空）。 */
    private String apiKey;

    /** 是否清空已保存的 API Key（仅更新时有效，优先于 apiKey 生效）。 */
    private Boolean clearApiKey;

    /** 默认模型名。 */
    private String model;

    /** 上下文窗口 token 数（null 或 ≤0 表示使用默认 1000000）。 */
    private Long contextWindow;

    /** 是否开启 thinking 参数（可为 null，表示使用默认/保持原值）。 */
    private Boolean thinking;

    /** 是否启用（可为 null）。 */
    private Boolean enabled;
}
