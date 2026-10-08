package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/**
 * 图片识别配置保存请求体（单行）。
 *
 * <p>更新语义：缺省字段保持原值；apiKey 非空视为「重填」，
 * clearApiKey=true 视为「清空已保存的 Key」（与“留空不变”区分）。
 */
@Data
public class VisionSaveDTO {

    private Boolean enabled;

    /** 预设 key（qwen/openai/...）或 custom。 */
    private String providerKey;

    private String name;

    private String baseUrl;

    /** API Key（可选；非空表示覆盖，空且 clearApiKey=true 表示清空）。 */
    private String apiKey;

    /** 是否清空已保存的 API Key（仅更新时有效，优先于 apiKey 生效）。 */
    private Boolean clearApiKey;

    private String model;

    /** 单张图片大小上限（MB），1~50。 */
    private Integer maxImageMb;

    /** 单次识别图片数量上限，1~20。 */
    private Integer maxImages;

    /** 单次识别请求超时（秒），10~600。 */
    private Integer timeoutSeconds;

    private Boolean allowRemote;

    private String extraPrompt;
}
