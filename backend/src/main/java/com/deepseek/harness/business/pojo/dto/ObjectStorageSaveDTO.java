package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 对象存储保存请求体（单行；缺省/空字符串字段保持原值，secret 留空不覆盖）。 */
@Data
public class ObjectStorageSaveDTO {

    private String endpoint;

    private String region;

    private String accessKey;

    private String secretKey;

    private String bucket;

    /** 访问风格：true=路径风格(MinIO/自建)，false=虚拟主机风格(阿里云 OSS/腾讯 COS/AWS)；null 表示保持原值。 */
    private Boolean pathStyle;

    private String pathPrefix;

    private String publicBase;

    private Boolean enabled;
}
