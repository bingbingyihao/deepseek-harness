package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 远程工具的 fail-closed 约束测试。
 *
 * <p>覆盖两条「配错就会出事」的底线：
 *
 * <ol>
 *   <li><b>未绑定服务器时一律拒绝</b>：绝不退化成「操作本地」或「默认服务器」。
 *   <li><b>远程工具都实现 RemoteTool 标记</b>：审批链路靠它识别远程操作并绕过 {@code trustWrite}；
 *       漏标一个工具，那条命令就可能在「本次任务都允许」下被静默执行。
 * </ol>
 */
class RemoteToolContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 构造一个只依赖 mock 的最小 SshExecTool（不触网：未绑定服务器时应在连接前就拒绝）。 */
    private SshExecTool execTool() {
        return new SshExecTool(null, null);
    }

    private JsonNode json(String raw) throws Exception {
        return objectMapper.readTree(raw);
    }

    @Test
    @DisplayName("未绑定服务器时 ssh_exec 拒绝执行，且提示去绑定")
    void execRejectsWhenNoServer() throws Exception {
        ToolResult result = execTool().execute(new ToolContext(null, 1L, null), json("{\"command\":\"ls\"}"));

        assertFalse(result.ok(), "未绑定服务器必须失败");
        assertTrue(result.content().contains("未绑定服务器"), result.content());
    }

    @Test
    @DisplayName("未绑定服务器时 ssh_read / ssh_write 同样拒绝")
    void otherRemoteToolsRejectWhenNoServer() throws Exception {
        ToolResult read =
                new SshReadTool(null, null).execute(new ToolContext(null, 1L, null), json("{\"path\":\"/etc/hosts\"}"));
        assertFalse(read.ok());
        assertTrue(read.content().contains("未绑定服务器"), read.content());

        ToolResult write = new SshWriteTool(null, null)
                .execute(new ToolContext(null, 1L, null), json("{\"path\":\"/tmp/a\",\"content\":\"x\"}"));
        assertFalse(write.ok());
        assertTrue(write.content().contains("未绑定服务器"), write.content());
    }

    @Test
    @DisplayName("禁止规则在工具层就拦（不必等到审批）")
    void execRejectsBlockedCommand() throws Exception {
        ToolResult result = execTool().execute(new ToolContext(null, 1L, null), json("{\"command\":\"rm -rf /\"}"));

        assertFalse(result.ok());
        assertTrue(result.content().contains("禁止规则"), result.content());
    }

    @Test
    @DisplayName("四个 SSH 工具都必须实现 RemoteTool 标记接口")
    void allSshToolsImplementRemoteMarker() {
        assertTrue(new SshExecTool(null, null) instanceof RemoteTool, "ssh_exec 必须实现 RemoteTool");
        assertTrue(new SshReadTool(null, null) instanceof RemoteTool, "ssh_read 必须实现 RemoteTool");
        assertTrue(new SshWriteTool(null, null) instanceof RemoteTool, "ssh_write 必须实现 RemoteTool");
        assertTrue(new SshUploadTool(null, null) instanceof RemoteTool, "ssh_upload 必须实现 RemoteTool");
    }

    @Test
    @DisplayName("ssh_read 是只读能力；ssh_exec/write/upload 是写能力")
    void capabilityClassification() {
        assertEquals(ToolRegistry.CAP_READ, new SshReadTool(null, null).capability());
        assertEquals(ToolRegistry.CAP_WRITE, new SshExecTool(null, null).capability());
        assertEquals(ToolRegistry.CAP_WRITE, new SshWriteTool(null, null).capability());
        assertEquals(ToolRegistry.CAP_WRITE, new SshUploadTool(null, null).capability());
    }

    @Test
    @DisplayName("工具参数 schema 不接受服务器参数——目标由会话绑定决定")
    void parametersDoNotExposeServerSelection() {
        for (Tool tool : new Tool[] {
            new SshExecTool(null, null),
            new SshReadTool(null, null),
            new SshWriteTool(null, null),
            new SshUploadTool(null, null)
        }) {
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) tool.parameters().get("properties");
            assertFalse(props.containsKey("server"), tool.name() + " 不应暴露 server 参数");
            assertFalse(props.containsKey("server_id"), tool.name() + " 不应暴露 server_id 参数");
            assertFalse(props.containsKey("host"), tool.name() + " 不应暴露 host 参数");
            // 禁止模型塞额外参数：防止它自创一个字段去切换目标
            assertEquals(Boolean.FALSE, tool.parameters().get("additionalProperties"));
        }
    }

    @Test
    @DisplayName("ssh_exec 的 commandOf 能取出命令（用于风险分级与脱敏展示）")
    void commandExtraction() throws Exception {
        SshExecTool tool = execTool();
        assertEquals("systemctl restart nginx", tool.commandOf(json("{\"command\":\"systemctl restart nginx\"}")));
        assertNull(tool.commandOf(json("{}")));
    }
}
