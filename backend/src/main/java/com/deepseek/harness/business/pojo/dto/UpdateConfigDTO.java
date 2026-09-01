package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 更新配置请求体（可只传需要修改的字段）。 */
@Data
public class UpdateConfigDTO {

    private String model;

    private String preset;

    private String permission;

    private String thinking;
}
