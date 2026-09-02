package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 新建工作区请求体。 */
@Data
public class CreateWorkspaceDTO {

    @NotBlank(message = "工作区名称不能为空")
    @Size(max = 100, message = "名称过长")
    private String name;

    /** 工作区根目录（绝对路径，可空）。 */
    @Size(max = 500, message = "路径过长")
    private String path;
}
