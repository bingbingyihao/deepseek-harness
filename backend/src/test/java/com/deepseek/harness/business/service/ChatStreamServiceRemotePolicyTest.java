package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.RemotePolicies;
import com.deepseek.harness.business.tool.SshExecTool;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * 服务器命令执行策略在「审批门控」这一层的落点测试。
 *
 * <p>为什么必须单独测这一层：{@code RemotePoliciesTest} 只证明策略表本身判断正确，
 * 但「策略正确却没接到运行上下文上」是完全可能的——{@code Run.remotePolicy} 忘了赋值、
 * 或门控仍然只看会话权限，都会让配置形同虚设，而所有策略单测依旧全绿。
 *
 * <p>这里直接驱动 {@link ChatStreamService#remoteNeedsAsk}，它是
 * {@code askIfNeeded} 决定「要不要弹审批」的唯一依据。
 */
class ChatStreamServiceRemotePolicyTest {

    private ChatStreamService service() {
        // 远程工具名需要能解析成 RemoteTool（据此判级），故注册一个真实实现
        ToolRegistry registry = new ToolRegistry(List.of(new SshExecTool(null, null)));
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
                Mockito.mock(com.deepseek.harness.business.mcp.McpManager.class),
                registry,
                null,
                null,
                new ObjectMapper(),
                null,
                null);
    }

    private ChatStreamService.Run runWithPolicy(String policy) {
        ChatStreamService.Run run = new ChatStreamService.Run(1L);
        run.remotePolicy = policy;
        return run;
    }

    @Test
    @DisplayName("默认策略为逐条确认：所有命令都要问")
    void 默认策略逐条确认() {
        ChatStreamService service = service();
        ChatStreamService.Run run = new ChatStreamService.Run(1L);

        // 未显式赋值时必须是逐条确认（fail-closed 的默认值本身也要被守住）
        assertTrue(service.remoteNeedsAsk(run, "uname -a"), "只读命令在默认策略下仍需确认");
        assertTrue(service.remoteNeedsAsk(run, "systemctl restart nginx"), "变更命令在默认策略下仍需确认");
    }

    @Test
    @DisplayName("统一允许：只读与变更都不再询问")
    void 统一允许不再询问() {
        ChatStreamService service = service();
        ChatStreamService.Run run = runWithPolicy(RemotePolicies.ALLOW_ALL);

        assertFalse(service.remoteNeedsAsk(run, "uname -a"));
        assertFalse(service.remoteNeedsAsk(run, "systemctl restart nginx"));
    }

    @Test
    @DisplayName("只读自动：只读放行，变更仍询问")
    void 只读自动只放行只读() {
        ChatStreamService service = service();
        ChatStreamService.Run run = runWithPolicy(RemotePolicies.AUTO_READ);

        assertFalse(service.remoteNeedsAsk(run, "uname -a && df -h"), "只读命令应直接执行");
        assertTrue(service.remoteNeedsAsk(run, "systemctl restart nginx"), "变更命令仍需人工确认");
        assertTrue(service.remoteNeedsAsk(run, "reboot"), "高危命令仍需人工确认");
    }

    @Test
    @DisplayName("禁止类命令即使在统一允许下也要让用户看到")
    void 禁止类命令统一允许下仍需确认() {
        ChatStreamService service = service();
        ChatStreamService.Run run = runWithPolicy(RemotePolicies.ALLOW_ALL);

        assertTrue(service.remoteNeedsAsk(run, "rm -rf /"), "禁止类命令不能被静默处理");
    }

    @Test
    @DisplayName("命令为空时按只读处理，不因空值误判为高危或放行")
    void 空命令按只读处理() {
        ChatStreamService service = service();

        // 逐条确认：仍要问（不能因为命令为空就放行）
        assertTrue(service.remoteNeedsAsk(runWithPolicy(RemotePolicies.ASK_EACH), null));
        assertTrue(service.remoteNeedsAsk(runWithPolicy(RemotePolicies.ASK_EACH), "   "));
        // 只读自动：空命令视为只读，不再询问（例如 ssh_read 的 path 类调用）
        assertFalse(service.remoteNeedsAsk(runWithPolicy(RemotePolicies.AUTO_READ), null));
        assertFalse(service.remoteNeedsAsk(runWithPolicy(RemotePolicies.AUTO_READ), ""));
    }

    @Test
    @DisplayName("脏策略值在门控上等价于逐条确认")
    void 脏策略等价于逐条确认() {
        ChatStreamService service = service();

        assertTrue(service.remoteNeedsAsk(runWithPolicy("随便写的值"), "uname -a"));
        assertTrue(service.remoteNeedsAsk(runWithPolicy(null), "uname -a"));
        assertTrue(service.remoteNeedsAsk(runWithPolicy(""), "uname -a"));
    }
}
