package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.business.service.SshSessionManager;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 远程命令执行工具（{@code ssh_exec}）：在当前会话绑定的服务器上执行一条 shell 命令。
 *
 * <p>几条关键设计：
 *
 * <ul>
 *   <li><b>不接受 server 参数</b>：目标服务器由会话绑定决定（{@code ToolContext.serverId}）。
 *       若让模型传服务器，工作区里一个恶意 README 就能诱导它把命令发到任意机器。
 *   <li><b>审计先落库再执行</b>：命令可能把服务器搞挂/连接中断，先写才能查到「最后执行到哪」。
 *   <li><b>禁止规则在这里就拦</b>：命中 {@link RemoteRisk#isBlocked} 的命令一律不执行，
 *       用户想跑可以走「我来执行」自己跑。
 *   <li><b>输出有界</b>：{@link SshSessionManager} 内部已做滚动截断，这里再做头尾保留式截断。
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class SshExecTool implements RemoteTool {

    public static final String NAME = "ssh_exec";

    private final SshSessionManager sessions;
    private final SshAuditService audit;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "在【当前会话已绑定的远程服务器】上执行一条 shell 命令，返回退出码与输出。"
                + "这是真实的生产服务器操作：请先用只读命令探测环境（uname -a、df -h、systemctl status X、docker ps、ss -lntp），"
                + "确认后再动手；每一步只做一件小事。"
                + "命令必须非交互（禁止 vi/top/less 等；apt 需加 -y 与 DEBIAN_FRONTEND=noninteractive）；"
                + "长任务（编译、下载）请用 nohup 后台运行后再查询。"
                + "命中禁止规则的高危命令永远不会被执行；其余命令是否需要你人工确认，取决于「设置-服务器」里的"
                + "“服务器命令执行策略”（默认逐条确认，可改为只读自动 / 统一允许）。"
                + "同一操作连续失败两次请停下说明卡点，不要反复重试。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("command", Map.of("type", "string", "description", "要执行的 shell 命令"));
        props.put("timeout_seconds", Map.of("type", "integer", "description", "执行超时秒数（默认 60，最大 300）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.List.of("command"));
        // 显式禁止额外参数：尤其防止模型自己编一个 server/host 参数去切换目标
        schema.put("additionalProperties", false);
        return schema;
    }

    @Override
    public String commandOf(JsonNode args) {
        JsonNode node = args == null ? null : args.get("command");
        return node == null || node.isNull() ? null : node.asText();
    }

    @Override
    public String targetOf(ToolContext ctx) {
        return sessions.displayName(ctx);
    }

    /** 审批预览：目标服务器 + 风险等级 + 完整命令（用户据此判断）。 */
    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        String command = commandOf(args);
        if (command == null || command.isBlank()) {
            return null;
        }
        String level = RemoteRisk.levelOf(command);
        StringBuilder sb = new StringBuilder();
        sb.append("目标服务器：").append(targetOf(ctx)).append('\n');
        sb.append("风险等级：").append(RemoteRisk.labelOf(level)).append('\n');
        if (RemoteRisk.DANGEROUS.equals(level)) {
            sb.append("⚠ 该命令影响面较大，建议选择「我来执行」自行核对后运行\n");
        }
        sb.append("命令：\n").append(CommandMask.mask(command));
        return sb.toString();
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String command = requireText(args, "command");
        if (command.isBlank()) {
            return ToolResult.error("command 不能为空");
        }
        // 禁止规则优先于一切判断：无论是否绑定服务器、无论用户怎么审批，这类命令都不由 agent 执行。
        // 排在绑定检查之前，是为了让「这条命令本身被禁止」这个事实不会被「没绑定服务器」掩盖。
        if (RemoteRisk.isBlocked(command)) {
            return ToolResult.error("该命令命中禁止规则，不能由 agent 执行（如确需执行，请用户选择「我来执行」自行运行）：" + CommandMask.mask(command));
        }
        if (!ctx.hasServer()) {
            return ToolResult.error("当前会话未绑定服务器。请先在「设置-服务器」添加服务器，" + "并在会话中选择目标服务器后再操作。");
        }
        int timeout = args != null && args.get("timeout_seconds") != null
                ? args.get("timeout_seconds").asInt(SshSessionManager.DEFAULT_TIMEOUT_SEC)
                : SshSessionManager.DEFAULT_TIMEOUT_SEC;

        // 审计先落库：接下来无论命令把机器搞挂还是连接断开，都能查到这条
        Long logId =
                audit.begin(ctx.sessionId(), ctx.serverId(), serverNameOf(ctx), command, RemoteRisk.levelOf(command));
        try {
            SshSessionManager.ExecResult result = sessions.exec(ctx, command, timeout);
            audit.finish(logId, result.exitCode(), result.output(), result.durationMs());
            return ToolResult.ok(format(result));
        } catch (Exception e) {
            audit.fail(logId, e.getMessage());
            return ToolResult.error("远程执行失败：" + e.getMessage());
        }
    }

    /** 统一输出格式：退出码在最前，便于模型判断成功与否。 */
    private String format(SshSessionManager.ExecResult result) {
        String output = result.output();
        if (output == null || output.isBlank()) {
            output = "（无输出）";
        }
        return "退出码: " + result.exitCode() + "\n耗时: " + result.durationMs() + "ms\n\n" + output;
    }

    private String serverNameOf(ToolContext ctx) {
        try {
            return sessions.serverNameOf(ctx.serverId());
        } catch (Exception e) {
            return null;
        }
    }
}
