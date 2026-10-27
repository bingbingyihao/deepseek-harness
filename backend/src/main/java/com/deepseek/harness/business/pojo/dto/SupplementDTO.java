package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 生成过程中追加补充说明的请求体。
 *
 * <p>与「发送消息」的区别：它不新开一轮对话，而是插进正在执行的任务里。
 * 因此内容应当是「补充/修正当前任务」的一句话，而不是一个全新的任务描述。
 */
@Data
public class SupplementDTO {

    /** 补充内容（落库为一条 user 消息，并在下一轮边界注入模型上下文）。 */
    @NotBlank(message = "补充内容不能为空")
    @Size(max = 4000, message = "补充内容过长（上限 4000 字符）")
    private String content;
}
