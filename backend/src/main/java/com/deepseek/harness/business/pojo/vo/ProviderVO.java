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

    /**
     * 是否为「共享兜底」记录（数据库中 user_id 为 NULL）。
     *
     * <p>这类记录是「默认提供给所有用户」的，对每个用户都可见，
     * 但<b>不属于任何具体用户</b>：前端据此把它标记为「系统默认」并禁用编辑，
     * 避免用户以为是自己建的、改了却发现改不动（或改到影响所有人）。
     */
    private boolean shared;
}
