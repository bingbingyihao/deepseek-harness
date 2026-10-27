package com.deepseek.harness.business.pojo.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 服务器配置保存请求。
 *
 * <p>密码字段语义与 {@code ProviderSaveDTO.apiKey} 一致：<b>留空表示保持原值</b>（修改时无需重输），
 * 显式清除请置 {@link #clearPassword}。
 */
@Data
public class RemoteServerSaveDTO {

    @Size(max = 100, message = "名称过长")
    private String name;

    @Size(max = 200, message = "主机地址过长")
    private String host;

    private Integer port;

    @Size(max = 100, message = "用户名过长")
    private String username;

    /** password / key；缺省 password。 */
    private String authType;

    /** 明文密码：留空=保持原值。仅在本次请求内存中短暂存在，入库前即加密。 */
    private String password;

    /** 显式清除已保存的密码（与「留空不变」区分）。 */
    private Boolean clearPassword;

    @Size(max = 500, message = "私钥路径过长")
    private String keyPath;

    @Size(max = 500, message = "备注过长")
    private String remark;

    private Boolean enabled;
}
