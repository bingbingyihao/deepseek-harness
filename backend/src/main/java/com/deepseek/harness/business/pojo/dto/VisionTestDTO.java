package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 「测试识别」请求体：用当前保存的图片识别配置对一张图片做一次真实调用。
 *
 * <p>图片只支持对象存储附件 key（与上传附件同一存储），避免把本机任意路径暴露给该接口。
 */
@Data
public class VisionTestDTO {

    /** 待识别的附件 key（上传附件接口返回的 key）。 */
    @NotBlank(message = "请选择或填写要识别的附件 key")
    @Size(max = 500, message = "附件 key 过长")
    private String key;

    /** 自定义提示词；留空时用默认提示词。 */
    @Size(max = 1000, message = "提示词过长")
    private String prompt;
}
