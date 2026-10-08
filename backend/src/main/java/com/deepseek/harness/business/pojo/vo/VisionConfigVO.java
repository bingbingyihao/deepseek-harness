package com.deepseek.harness.business.pojo.vo;

import lombok.Data;

/** 图片识别配置视图（API Key 脱敏，仅标记是否已配置）。 */
@Data
public class VisionConfigVO {

    private Long id;

    /** 是否启用图片识别工具。 */
    private boolean enabled;

    /** 预设 key（qwen/openai/...）或 custom。 */
    private String providerKey;

    private String name;

    private String baseUrl;

    /** 是否已配置独立的 API Key（true 表示已填；明文不回传）。 */
    private boolean apiKeyConfigured;

    /** API Key 是否回退到「设置-模型」的当前生效提供商（未单独配置时为 true）。 */
    private boolean apiKeyFromProvider;

    private String model;

    /** 单张图片大小上限（MB）。 */
    private int maxImageMb;

    /** 单次识别图片数量上限。 */
    private int maxImages;

    /** 单次识别请求超时（秒）。 */
    private int timeoutSeconds;

    /** 是否允许识别公网图片 URL。 */
    private boolean allowRemote;

    private String extraPrompt;
}
