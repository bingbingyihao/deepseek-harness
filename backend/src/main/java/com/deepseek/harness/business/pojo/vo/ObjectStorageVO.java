package com.deepseek.harness.business.pojo.vo;

import lombok.Data;

/** 对象存储配置视图（AccessKey / SecretKey 脱敏，仅标记是否已配置）。 */
@Data
public class ObjectStorageVO {

    private Long id;

    private String endpoint;

    private String region;

    private boolean accessKeyConfigured;

    private boolean secretKeyConfigured;

    private String bucket;

    /** 访问风格：true=路径风格(MinIO/自建)，false=虚拟主机风格(阿里云 OSS/腾讯 COS/AWS)。 */
    private boolean pathStyle;

    private String pathPrefix;

    private String publicBase;

    private boolean enabled;
}
