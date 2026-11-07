package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/** 新建项目群请求体。 */
@Data
public class CreateTeamGroupDTO {

    @Size(max = 100, message = "标题过长")
    private String title;

    /** 项目目标（可选）：建群时可以先只给一句目标，剩下的交给需求收集师问。 */
    @Size(max = 2000, message = "项目目标过长")
    private String goal;
}
