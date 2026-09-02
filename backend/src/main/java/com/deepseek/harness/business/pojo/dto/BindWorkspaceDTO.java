package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 为会话绑定工作区文件夹的请求体。 */
@Data
public class BindWorkspaceDTO {

    @NotBlank(message = "请选择工作区文件夹")
    @Size(max = 500, message = "路径过长")
    private String path;
}
