package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 「AI 解释该命令」请求体。 */
@Data
public class ExplainCommandDTO {

    @NotBlank(message = "命令内容不能为空")
    @Size(max = 20000, message = "命令内容过长")
    private String command;
}
