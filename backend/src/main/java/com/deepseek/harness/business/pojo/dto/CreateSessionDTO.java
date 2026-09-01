package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/** 新建会话请求体。 */
@Data
public class CreateSessionDTO {

    @Size(max = 100, message = "标题过长")
    private String title;
}
