package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 图片识别配置实体（设置-图片识别，单行配置）。 */
@Data
@TableName("vision_config")
public class VisionConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 是否启用图片识别工具：1 是 / 0 否。 */
    private Integer enabled;

    /** 预设 key（qwen/openai/...）或 custom。 */
    private String providerKey;

    /** 展示名称。 */
    private String name;

    /** OpenAI 兼容接口地址。 */
    private String baseUrl;

    /** API Key；留空时回退到「设置-模型」中当前生效提供商，再回退环境变量 DEEPSEEK_API_KEY。 */
    private String apiKey;

    /** 多模态模型名，如 qwen-vl-max。 */
    private String model;

    /** 单张图片大小上限（MB）。 */
    private Integer maxImageMb;

    /** 单次识别图片数量上限。 */
    private Integer maxImages;

    /** 单次识别请求超时（秒）。 */
    private Integer timeoutSeconds;

    /** 是否允许识别公网图片 URL：1 是 / 0 否。 */
    private Integer allowRemote;

    /** 附加识别指令（可选）。 */
    private String extraPrompt;
}
