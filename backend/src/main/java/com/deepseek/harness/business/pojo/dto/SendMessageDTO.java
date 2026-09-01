package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 发送消息请求体。 */
@Data
public class SendMessageDTO {

    @NotBlank(message = "消息内容不能为空")
    @Size(max = 8000, message = "消息内容过长")
    private String content;
}
