package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 调整项目群成员请求体。
 *
 * <p>三个字段都可为空表示不修改：权限（决定它能用哪些工具）、模型（分工可选不同模型）、
 * 是否启用（关掉某个角色后调度不会再派给它）。
 */
@Data
public class UpdateTeamMemberDTO {

    @Size(max = 32, message = "权限值过长")
    private String permission;

    @Size(max = 200, message = "模型名过长")
    private String model;

    private Boolean enabled;
}
