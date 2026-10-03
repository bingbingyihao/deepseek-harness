package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/**
 * 内置工具接口。
 *
 * <p>实现由 Spring 自动收集到 {@link ToolRegistry}，对话时按权限过滤后以 OpenAI
 * {@code tools} 参数下发给模型；模型发起 tool_calls 后由 {@code ChatStreamService}
 * 调用 {@link #execute} 执行并回传结果。
 */
public interface Tool {

    /** 工具名（模型可见）。 */
    String name();

    /** 工具描述（模型可见，越具体越好）。 */
    String description();

    /**
     * 工具类别，用于按会话权限过滤：info=信息类 / read=只读文件 / write=写操作。
     */
    String capability();

    /** OpenAI function 的 parameters（JSON Schema）。 */
    Map<String, Object> parameters();

    /** 执行工具，返回给模型的文本结果。 */
    ToolResult execute(ToolContext ctx, JsonNode args);

    /**
     * 写类工具的「审批预览」：Ask 权限下工具执行前展示给用户，让用户看清将要写入/变更的内容。
     *
     * <p>缺省无预览（返回 null）。仅对会改动工作区内容的工具实现，且必须是<b>只读计算</b>：
     * 不得产生任何副作用；抛异常时由调用方捕获并降级为无预览。
     *
     * @return 供用户预览的文本（通常是 unified diff 或变更摘要），无预览时为 null
     */
    default String preview(ToolContext ctx, JsonNode args) {
        return null;
    }

    /** 读取必填字符串参数，缺失时抛 IllegalStateException。 */
    default String requireText(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        if (node == null || node.isNull()) {
            throw new IllegalStateException("缺少参数: " + field);
        }
        return node.asText();
    }
}
