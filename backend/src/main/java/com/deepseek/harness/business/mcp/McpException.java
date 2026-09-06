package com.deepseek.harness.business.mcp;

/** MCP 通信/连接异常（工具执行失败由上层转换为 ToolResult.error）。 */
public class McpException extends RuntimeException {

    public McpException(String message) {
        super(message);
    }

    public McpException(String message, Throwable cause) {
        super(message, cause);
    }
}
