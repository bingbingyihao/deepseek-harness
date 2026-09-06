package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 对象存储配置实体（设置-对象存储：S3 兼容，单行配置）。 */
@Data
@TableName("object_storage")
public class ObjectStorage {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** S3 兼容 endpoint。 */
    private String endpoint;

    /** 区域（可空）。 */
    private String region;

    /** AccessKey。 */
    private String accessKey;

    /** SecretKey。 */
    private String secretKey;

    /** Bucket。 */
    private String bucket;

    /** 访问风格：1=路径风格(path-style，MinIO/自建)，0=虚拟主机风格(virtual-hosted，阿里云 OSS/腾讯 COS/AWS)。 */
    private Integer pathStyle;

    /** 对象 key 前缀。 */
    private String pathPrefix;

    /** 公开访问前缀（可选）；留空则附件经后端代理下载。 */
    private String publicBase;

    /** 是否启用：1 是 / 0 否。 */
    private Integer enabled;
}
