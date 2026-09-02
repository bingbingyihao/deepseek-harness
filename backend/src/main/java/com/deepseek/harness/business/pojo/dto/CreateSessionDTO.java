package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/** 新建会话请求体。 */
@Data
public class CreateSessionDTO {

    @Size(max = 100, message = "标题过长")
    private String title;

    /**
     * 工作区文件夹绝对路径（可选）。
     *
     * <p>新会话在空会话态由用户先选择文件夹再发首条消息，后端按路径复用/自动创建工作区并绑定。
     */
    @Size(max = 500, message = "路径过长")
    private String path;
}
