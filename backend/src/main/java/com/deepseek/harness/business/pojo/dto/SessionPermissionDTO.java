package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 设置会话级权限覆盖的请求体（permission 为 Permissions 中的合法值，或空字符串表示清除覆盖）。 */
@Data
public class SessionPermissionDTO {

    private String permission;
}
