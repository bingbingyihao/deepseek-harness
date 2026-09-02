package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/** 更新工作区请求体（名称 / 根目录路径）。 */
@Data
public class UpdateWorkspaceDTO {

    @Size(max = 100, message = "名称过长")
    private String name;

    @Size(max = 500, message = "路径过长")
    private String path;
}
