package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 模型提供商实体（设置-模型）。 */
@Data
@TableName("model_provider")
public class ModelProvider {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 内置预设 key（deepseek/openai/...）或 custom。 */
    private String providerKey;

    /** 展示名称。 */
    private String name;

    /** OpenAI 兼容接口地址。 */
    private String baseUrl;

    /** API Key；留空时请求回退到环境变量 DEEPSEEK_API_KEY。 */
    private String apiKey;

    /** 默认模型名。 */
    private String model;

    /** 上下文窗口 token 数（null=使用默认 1000000，用于历史兜底截断与上下文占用展示）。 */
    private Long contextWindow;

    /** 是否开启 thinking 参数：1 是 / 0 否。 */
    private Integer thinking;

    /** 是否启用：1 是 / 0 否。 */
    private Integer enabled;

    /** 是否当前对话生效：1 是 / 0 否。 */
    private Integer active;
}
