package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/**
 * 会话绑定远程服务器请求。
 *
 * <p>{@code serverId} 传 null 表示解绑。服务器 id 由用户在此显式指定，
 * <b>绝不由模型通过工具参数决定</b>——否则工作区文件里的恶意指令可诱导模型操作任意服务器。
 */
@Data
public class BindServerDTO {

    private Long serverId;
}
