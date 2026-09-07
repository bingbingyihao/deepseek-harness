package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/**
 * 对象存储保存请求体（单行）。
 *
 * <p>更新语义：缺省字段保持原值；accessKey/secretKey 非空视为「重填」，
 * clearAccessKey/clearSecretKey=true 视为「清空已保存的 Key」（与“留空不变”区分）。
 */
@Data
public class ObjectStorageSaveDTO {

    private String endpoint;

    private String region;

    private String accessKey;

    private String secretKey;

    /** 是否清空已保存的 AccessKey（优先于 accessKey 生效）。 */
    private Boolean clearAccessKey;

    /** 是否清空已保存的 SecretKey（优先于 secretKey 生效）。 */
    private Boolean clearSecretKey;

    private String bucket;

    /** 访问风格：true=路径风格(MinIO/自建)，false=虚拟主机风格(阿里云 OSS/腾讯 COS/AWS)；null 表示保持原值。 */
    private Boolean pathStyle;

    private String pathPrefix;

    private String publicBase;

    private Boolean enabled;
}
