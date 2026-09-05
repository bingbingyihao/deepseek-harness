package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** 保存文件内容请求体。 */
@Data
public class SaveFileContentDTO {

    /** 根目录（绝对路径）。 */
    @NotBlank(message = "缺少根目录")
    @Size(max = 500, message = "根目录路径过长")
    private String root;

    /** 目标文件路径（根目录内绝对路径或相对路径）。 */
    @NotBlank(message = "缺少文件路径")
    @Size(max = 1000, message = "文件路径过长")
    private String path;

    /** 写入的完整文件内容（UTF-8；可为空字符串用于清空文件）。 */
    @NotNull(message = "文件内容不能为空")
    @Size(max = 2_000_000, message = "文件内容过大")
    private String content;
}
