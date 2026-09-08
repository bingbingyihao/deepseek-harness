package com.deepseek.harness.business.pojo.vo;

import lombok.Data;

/** 模型提供商视图（API Key 脱敏，仅标记是否已配置）。 */
@Data
public class ProviderVO {

    private Long id;

    private String providerKey;

    private String name;

    private String baseUrl;

    /** 是否已配置 API Key（true 表示已填；明文不回传）。 */
    private boolean apiKeyConfigured;

    private String model;

    /** 上下文窗口 token 数（null=默认 1000000）。 */
    private Long contextWindow;

    private boolean thinking;

    private boolean enabled;

    private boolean active;
}
