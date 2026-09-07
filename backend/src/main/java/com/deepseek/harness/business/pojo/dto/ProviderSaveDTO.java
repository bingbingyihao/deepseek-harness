package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 模型提供商新增/更新请求体（更新时缺省字段保持原值，apiKey 为空字符串视为保持原值）。 */
@Data
public class ProviderSaveDTO {

    /** 内置预设 key（deepseek/openai/...）或 custom。 */
    private String providerKey;

    /** 展示名称。 */
    private String name;

    /** OpenAI 兼容接口地址。 */
    private String baseUrl;

    /** API Key（可选）。 */
    private String apiKey;

    /** 默认模型名。 */
    private String model;

    /** 上下文窗口 token 数（null 或 ≤0 表示使用默认 128000）。 */
    private Long contextWindow;

    /** 是否开启 thinking 参数（可为 null，表示使用默认/保持原值）。 */
    private Boolean thinking;

    /** 是否启用（可为 null）。 */
    private Boolean enabled;
}
