package com.deepseek.harness.business.tool;

/** 工具执行结果：content 会作为 role=tool 消息回传给模型。 */
public record ToolResult(boolean ok, String content) {

    public static ToolResult ok(String content) {
        return new ToolResult(true, content);
    }

    public static ToolResult error(String message) {
        return new ToolResult(false, message);
    }
}
