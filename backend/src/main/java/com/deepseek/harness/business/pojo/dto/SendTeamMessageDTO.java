package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 项目群内发送消息请求体。 */
@Data
public class SendTeamMessageDTO {

    @NotBlank(message = "消息内容不能为空")
    @Size(max = 20000, message = "消息过长")
    private String content;
}
