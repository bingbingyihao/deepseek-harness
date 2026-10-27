package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 「AI 解释该命令」请求体。 */
@Data
public class ExplainCommandDTO {

    @jakarta.validation.constraints.NotBlank(message = "命令内容不能为空")
    @jakarta.validation.constraints.Size(max = 20000, message = "命令内容过长")
    private String command;

    /**
     * 是否强制重新解释（跳过进程内缓存）。
     *
     * <p>缓存 key 只含命令、不含模型名（换模型不该让缓存全失效），
     * 所以「换个模型再问一次」或「这次解释不满意」需要显式绕过缓存。
     */
    private Boolean refresh;
}
