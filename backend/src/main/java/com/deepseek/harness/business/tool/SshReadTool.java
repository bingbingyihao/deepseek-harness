package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.business.service.SshSessionManager;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 远程读文件工具（{@code ssh_read}）：只在服务器上读取文本内容，不修改任何状态。
 *
 * <p>能力类别刻意标成 {@code read} 而非 {@code write}：它确实只读，
 * 在「只读」权限下也应当可用，方便用户让 agent 先摸清环境而不必逐条批准。
 *
 * <p>但即使只读，它依然属于 {@link RemoteTool}：审批链路会把它当作远程操作对待，
 * 让用户在卡片上明确看到「正在读哪台机器的哪个文件」。
 */
@Component
@RequiredArgsConstructor
public class SshReadTool implements RemoteTool {

    public static final String NAME = "ssh_read";

    private static final int DEFAULT_MAX_BYTES = 8000;

    private final SshSessionManager sessions;
    private final SshAuditService audit;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "读取【当前会话已绑定的远程服务器】上的文本文件内容（如配置、日志）。" + "读取有字节上限，大文件请用 ssh_exec 配合 tail -n / grep 精确查询，避免灌爆上下文。";
    }

    @Override
    public String capability() {
        // 纯读：不修改远端状态，只读权限下也应可用
        return ToolRegistry.CAP_READ;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("path", Map.of("type", "string", "description", "远端文件的绝对路径，如 /etc/nginx/nginx.conf"));
        props.put("max_bytes", Map.of("type", "integer", "description", "最多读取的字节数（默认 8000，上限 20000）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.List.of("path"));
        schema.put("additionalProperties", false);
        return schema;
    }

    @Override
    public String commandOf(JsonNode args) {
        JsonNode node = args == null ? null : args.get("path");
        return node == null || node.isNull() ? null : "cat -- " + node.asText();
    }

    @Override
    public String targetOf(ToolContext ctx) {
        return sessions.displayName(ctx);
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        String path = args == null || args.get("path") == null
                ? null
                : args.get("path").asText();
        if (path == null || path.isBlank()) {
            return null;
        }
        return "目标服务器：" + targetOf(ctx) + "\n风险等级：只读\n读取文件：" + path;
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String path = requireText(args, "path");
        if (!ctx.hasServer()) {
            return ToolResult.error("当前会话未绑定服务器。请先在「设置-服务器」添加服务器，并在会话中选择目标服务器。");
        }
        int maxBytes = args != null && args.get("max_bytes") != null
                ? args.get("max_bytes").asInt(DEFAULT_MAX_BYTES)
                : DEFAULT_MAX_BYTES;

        Long logId = audit.begin(ctx.sessionId(), ctx.serverId(), serverNameOf(ctx), "cat -- " + path, RemoteRisk.READ);
        try {
            SshSessionManager.ExecResult result = sessions.readFile(ctx, path, maxBytes);
            audit.finish(logId, result.exitCode(), result.output(), result.durationMs());
            String output = result.output() == null || result.output().isBlank() ? "（文件为空或不存在）" : result.output();
            return ToolResult.ok("退出码: " + result.exitCode() + "\n文件: " + path + "\n\n" + output);
        } catch (Exception e) {
            audit.fail(logId, e.getMessage());
            return ToolResult.error("远程读取失败：" + e.getMessage());
        }
    }

    private String serverNameOf(ToolContext ctx) {
        try {
            return sessions.serverNameOf(ctx.serverId());
        } catch (Exception e) {
            return null;
        }
    }
}
