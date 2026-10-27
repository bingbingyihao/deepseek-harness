package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.business.service.SshSessionManager;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 远程写文件工具（{@code ssh_write}）：写入远端文本文件，<b>默认先备份原文件</b>。
 *
 * <p>备份是刻意做成默认行为的（{@code backup} 缺省 true）：它把「不可逆」的操作变成「可回滚」，
 * 成本极低而收益极高。备份路径 {@code <原文件>.bak.<时间戳>} 会进入审计日志，
 * 会话总结里也会自动给出还原命令（见 {@code SshAuditService#buildSummary}）。
 */
@Component
@RequiredArgsConstructor
public class SshWriteTool implements RemoteTool {

    public static final String NAME = "ssh_write";

    private final SshSessionManager sessions;
    private final SshAuditService audit;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "写入【当前会话已绑定的远程服务器】上的文本文件。默认会先把原文件备份为 <文件名>.bak.<时间戳>，"
                + "备份路径会记录在审计日志里，可用于回滚。"
                + "写入采用 base64 传输并先写临时文件再 mv，不会留下半截文件。"
                + "改动配置文件后请记得 reload/restart 对应服务并用只读命令验证结果。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("path", Map.of("type", "string", "description", "远端文件的绝对路径"));
        props.put("content", Map.of("type", "string", "description", "要写入的完整文件内容"));
        props.put(
                "backup",
                Map.of(
                        "type", "boolean",
                        "description", "是否先备份原文件（默认 true；仅在确认无需回滚时才可设为 false）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.List.of("path", "content"));
        schema.put("additionalProperties", false);
        return schema;
    }

    @Override
    public String commandOf(JsonNode args) {
        JsonNode node = args == null ? null : args.get("path");
        return node == null || node.isNull() ? null : "write " + node.asText();
    }

    @Override
    public String targetOf(ToolContext ctx) {
        return sessions.displayName(ctx);
    }

    /** 预览：只显示目标、路径与内容摘要（完整内容可能很大，卡片里展开会淹没重点）。 */
    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        if (args == null || args.get("path") == null) {
            return null;
        }
        String path = args.get("path").asText();
        boolean backup = args.get("backup") == null || args.get("backup").asBoolean(true);
        String content = args.get("content") == null ? "" : args.get("content").asText();
        StringBuilder sb = new StringBuilder();
        sb.append("目标服务器：").append(targetOf(ctx)).append('\n');
        sb.append("风险等级：变更\n");
        sb.append("写入文件：").append(path).append('\n');
        sb.append("原文件备份：").append(backup ? "是（.bak.<时间戳>，可回滚）" : "否（⚠ 不可回滚）").append('\n');
        sb.append("内容长度：").append(content.length()).append(" 字符\n");
        sb.append("\n--- 内容预览（前 1500 字符）---\n");
        sb.append(content.length() <= 1500 ? content : content.substring(0, 1500) + "\n…（已截断）");
        return sb.toString();
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String path = requireText(args, "path");
        String content = requireText(args, "content");
        if (!ctx.hasServer()) {
            return ToolResult.error("当前会话未绑定服务器。请先在「设置-服务器」添加服务器，并在会话中选择目标服务器。");
        }
        boolean backup =
                args == null || args.get("backup") == null || args.get("backup").asBoolean(true);

        Long logId =
                audit.begin(ctx.sessionId(), ctx.serverId(), serverNameOf(ctx), "write " + path, RemoteRisk.CHANGE);
        try {
            SshSessionManager.ExecResult result = sessions.writeFile(ctx, path, content, backup);
            audit.finish(logId, result.exitCode(), result.output(), result.durationMs());
            if (result.exitCode() != 0) {
                return ToolResult.error("写入失败（退出码 " + result.exitCode() + "）：" + result.output());
            }
            return ToolResult.ok("已写入 " + path + "（" + content.length() + " 字符）"
                    + (backup ? "\n原文件已备份为 " + path + ".bak.<时间戳>（见审计日志）" : "\n注意：本次未备份原文件")
                    + (result.output() == null || result.output().isBlank() ? "" : "\n\n" + result.output()));
        } catch (Exception e) {
            audit.fail(logId, e.getMessage());
            return ToolResult.error("远程写入失败：" + e.getMessage());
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
