package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** 更新配置请求体（可只传需要修改的字段）。 */
@Data
public class UpdateConfigDTO {

    private String model;

    private String preset;

    private String permission;

    private String thinking;

    /** 服务器命令执行审批策略（合法取值见 RemotePolicies）；null 表示不修改。 */
    private String remotePolicy;
}
