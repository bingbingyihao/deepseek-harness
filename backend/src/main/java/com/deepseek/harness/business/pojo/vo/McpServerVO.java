package com.deepseek.harness.business.pojo.vo;

import lombok.Data;

/**
 * MCP Server 视图（用于设置页列表/回显）。
 *
 * <p>与 ProviderVO 同理：env / headers 中可能包含令牌、密钥等敏感信息，
 * 不在响应中透出明文，仅以 {@code envConfigured} / {@code headersConfigured}
 * 标记是否已配置，供前端「留空保持不变」的编辑语义使用。
 */
@Data
public class McpServerVO {

    private Long id;

    private String name;

    /** 传输方式：stdio / http。 */
    private String transport;

    /** stdio 启动命令（如 npx）。 */
    private String command;

    /** stdio 参数，JSON 数组字符串。 */
    private String args;

    /** http 端点地址（Streamable HTTP）。 */
    private String url;

    /** 是否启用：true 是 / false 否。 */
    private boolean enabled;

    /** 是否已配置附加环境变量（明文不回传）。 */
    private boolean envConfigured;

    /** 是否已配置 http 请求头（明文不回传）。 */
    private boolean headersConfigured;
}
