package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.mcp.McpManager;
import com.deepseek.harness.business.tool.Tool;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.deepseek.harness.business.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * 工具执行侧权限门控测试（fail-closed 回归保护）。
 *
 * <p>权限过滤下发的工具定义只是「不给模型看」，并不能保证模型不会输出未下发的工具名
 * （幻觉、多轮历史残留、或被工作区文件内容 prompt injection 诱导）。因此
 * {@code ChatStreamService#executeTool} 必须在执行前按本次运行生效的权限再复检一次：
 * 这条约束一旦退化，只读/禁止权限下的写类工具会被直接执行且绕过 Ask 审批，
 * 反而比 Ask 更宽松。本测试直接驱动真实门控逻辑断言这一点。
 */
class ChatStreamServiceToolPermissionTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 记录工具是否真的被执行过。 */
    private final AtomicBoolean executed = new AtomicBoolean(false);

    private Tool stubTool(String name, String capability) {
        Tool tool = Mockito.mock(Tool.class);
        when(tool.name()).thenReturn(name);
        when(tool.capability()).thenReturn(capability);
        when(tool.execute(any(ToolContext.class), any(JsonNode.class))).thenAnswer(invocation -> {
            executed.set(true);
            return ToolResult.ok("工具已执行");
        });
        return tool;
    }

    private ChatStreamService serviceWith(List<Tool> tools) {
        ToolRegistry registry = new ToolRegistry(tools);
        return new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Mockito.mock(McpManager.class),
                registry,
                null,
                null,
                objectMapper,
                null,
                null);
    }

    private DeepSeekClient.ToolCallRef call(String name) {
        return new DeepSeekClient.ToolCallRef("call_1", name, "{}");
    }

    private ChatStreamService.Run runWithPermission(String permission) {
        ChatStreamService.Run run = new ChatStreamService.Run(1L);
        run.effectivePermission = permission;
        return run;
    }

    private boolean containsPermissionHint(ToolResult result) {
        return !result.ok() && result.content() != null && result.content().contains("不允许执行工具");
    }

    @Test
    void 只读权限下写工具被拒绝且不执行() {
        Tool writeTool = stubTool("write_file", ToolRegistry.CAP_WRITE);
        ChatStreamService service = serviceWith(List.of(writeTool));

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY), call("write_file"), new ToolContext(null, 1L, null));

        assertFalse(result.ok(), "只读权限下写工具必须失败");
        assertTrue(containsPermissionHint(result), "拒绝原因应说明权限不允许，实际：" + result.content());
        assertFalse(executed.get(), "只读权限下写工具绝不能被执行");
    }

    @Test
    void 禁止权限下只读工具同样被拒绝_不再比Ask更宽松() {
        Tool readTool = stubTool("read_file", ToolRegistry.CAP_READ);
        ChatStreamService service = serviceWith(List.of(readTool));

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.FORBIDDEN), call("read_file"), new ToolContext(null, 1L, null));

        assertFalse(result.ok());
        assertTrue(containsPermissionHint(result));
        assertFalse(executed.get(), "禁止权限下任何工具都不得执行");
    }

    @Test
    void 未知权限值按禁止处理_fail_closed() {
        Tool readTool = stubTool("read_file", ToolRegistry.CAP_READ);
        ChatStreamService service = serviceWith(List.of(readTool));

        ToolResult result =
                service.executeTool(runWithPermission("脏数据"), call("read_file"), new ToolContext(null, 1L, null));

        assertFalse(result.ok());
        assertFalse(executed.get(), "无法识别的权限值必须等价于禁止");
    }

    @Test
    void 只读权限下只读工具正常执行() {
        ChatStreamService service = serviceWith(List.of(stubTool("read_file", ToolRegistry.CAP_READ)));

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY), call("read_file"), new ToolContext(null, 1L, null));

        assertTrue(result.ok(), "只读权限应放行只读工具");
        assertTrue(executed.get());
    }

    @Test
    void ask与全部允许下写工具可执行() {
        for (String permission : List.of(Permissions.ASK, Permissions.ALLOW_ALL)) {
            executed.set(false);
            ChatStreamService service = serviceWith(List.of(stubTool("write_file", ToolRegistry.CAP_WRITE)));

            ToolResult result = service.executeTool(
                    runWithPermission(permission), call("write_file"), new ToolContext(null, 1L, null));

            assertTrue(result.ok(), permission + " 应放行写工具");
            assertTrue(executed.get(), permission + " 下写工具应被执行");
        }
    }

    @Test
    void 只读权限下MCP工具被拒绝且不调用外部进程() {
        McpManager mcpManager = Mockito.mock(McpManager.class);
        when(mcpManager.isMcpTool(anyString())).thenReturn(true);
        ToolRegistry registry = new ToolRegistry(List.of());
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null,
                null,
                null,
                null,
                null,
                null,
                Mockito.mock(SshAuditService.class),
                null,
                mcpManager,
                registry,
                null,
                null,
                objectMapper,
                null,
                null);

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY), call("mcp__1__doThing"), new ToolContext(null, 1L, null));

        assertFalse(result.ok(), "MCP 工具属写类，只读权限下必须拒绝");
        assertTrue(containsPermissionHint(result));
        Mockito.verify(mcpManager, Mockito.never()).callTool(anyString(), any(), any());
    }

    @Test
    void 全部允许下MCP工具正常调用() {
        McpManager mcpManager = Mockito.mock(McpManager.class);
        when(mcpManager.isMcpTool(anyString())).thenReturn(true);
        when(mcpManager.callTool(anyString(), any(), any())).thenReturn("mcp 结果");
        ToolRegistry registry = new ToolRegistry(List.of());
        ChatStreamService service = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null,
                null,
                null,
                null,
                null,
                null,
                Mockito.mock(SshAuditService.class),
                null,
                mcpManager,
                registry,
                null,
                null,
                objectMapper,
                null,
                null);
        ToolResult result = service.executeTool(
                runWithPermission(Permissions.ALLOW_ALL), call("mcp__1__doThing"), new ToolContext(null, 1L, null));

        assertTrue(result.ok());
        assertEquals("mcp 结果", result.content());
        Mockito.verify(mcpManager).callTool(anyString(), any(), any());
    }

    @Test
    void 未知工具名返回错误且不抛异常() {
        ChatStreamService service = serviceWith(List.of());

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.ALLOW_ALL), call("no_such_tool"), new ToolContext(null, 1L, null));

        assertFalse(result.ok());
        assertTrue(result.content().contains("未知工具"));
    }

    @Test
    void 工具抛异常时降级为错误结果而不是让运行崩溃() {
        Tool broken = Mockito.mock(Tool.class);
        when(broken.name()).thenReturn("read_file");
        when(broken.capability()).thenReturn(ToolRegistry.CAP_READ);
        when(broken.execute(any(ToolContext.class), any(JsonNode.class))).thenThrow(new IllegalStateException("内部错误"));
        ChatStreamService service = serviceWith(List.of(broken));

        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY), call("read_file"), new ToolContext(null, 1L, null));

        assertFalse(result.ok());
        assertTrue(result.content().contains("工具执行失败"), "应返回可读错误，实际：" + result.content());
    }

    @Test
    void 参数非法JSON被容忍为空对象() {
        ChatStreamService service = serviceWith(List.of(stubTool("read_file", ToolRegistry.CAP_READ)));
        // 非法 JSON 不应让门控或执行阶段抛异常（降级为 {}）
        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY),
                new DeepSeekClient.ToolCallRef("call_1", "read_file", "{ 不是 json"),
                new ToolContext(null, 1L, null));

        assertTrue(result.ok());
    }

    @Test
    void 权限参数为null时按禁止处理() {
        ChatStreamService service = serviceWith(List.of(stubTool("read_file", ToolRegistry.CAP_READ)));

        ToolResult result =
                service.executeTool(runWithPermission(null), call("read_file"), new ToolContext(null, 1L, null));

        assertFalse(result.ok());
        assertFalse(executed.get(), "权限为 null 必须等价于禁止");
    }

    /** 空字符串参数也要能被解析为空对象（不抛异常）。 */
    @Test
    void 空参数按空对象处理() {
        ChatStreamService service = serviceWith(List.of(stubTool("read_file", ToolRegistry.CAP_READ)));
        ToolResult result = service.executeTool(
                runWithPermission(Permissions.READ_ONLY),
                new DeepSeekClient.ToolCallRef("call_1", "read_file", ""),
                new ToolContext(null, 1L, null));
        assertTrue(result.ok());
    }
}
