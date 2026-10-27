package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.business.service.SshSessionManager;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 远程上传工具（{@code ssh_upload}）：把<b>工作区内</b>的文件传到服务器。
 *
 * <p>本地路径强制走 {@link ToolContext#resolve}：只能上传当前工作区内的文件，
 * 防止模型把 {@code ~/.ssh/id_rsa}、{@code /etc/passwd} 这类本机敏感文件传到远端。
 *
 * <p>上传大小有上限：本项目面向配置文件/脚本/小构件，动辄几百 MB 的产物应走 CI 或对象存储，
 * 而不是经一键对话把内存和带宽吃满。
 */
@Component
@RequiredArgsConstructor
public class SshUploadTool implements RemoteTool {

    public static final String NAME = "ssh_upload";

    /** 单次上传上限（字节）。 */
    private static final int MAX_UPLOAD_BYTES = 8 * 1024 * 1024;

    private final SshSessionManager sessions;
    private final SshAuditService audit;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "把【当前工作区内】的本地文件上传到【当前会话已绑定的远程服务器】上的指定路径。"
                + "本地路径只能是工作区内的相对路径（不能是绝对路径，也不能越出工作区）。"
                + "单次上限 8MB；更大的产物请用对象存储或 CI 分发。默认会先备份远端同名文件。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("local_path", Map.of("type", "string", "description", "工作区内的相对路径，如 dist/app.jar"));
        props.put("remote_path", Map.of("type", "string", "description", "远端目标绝对路径，如 /opt/app/app.jar"));
        props.put("backup", Map.of("type", "boolean", "description", "是否先备份远端同名文件（默认 true）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.List.of("local_path", "remote_path"));
        schema.put("additionalProperties", false);
        return schema;
    }

    @Override
    public String commandOf(JsonNode args) {
        JsonNode node = args == null ? null : args.get("remote_path");
        return node == null || node.isNull() ? null : "upload → " + node.asText();
    }

    @Override
    public String targetOf(ToolContext ctx) {
        return sessions.displayName(ctx);
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        if (args == null || args.get("remote_path") == null) {
            return null;
        }
        String local =
                args.get("local_path") == null ? "?" : args.get("local_path").asText();
        String remote = args.get("remote_path").asText();
        return "目标服务器：" + targetOf(ctx) + "\n风险等级：变更\n上传：" + local + " → " + remote;
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String localPath = requireText(args, "local_path");
        String remotePath = requireText(args, "remote_path");
        if (!ctx.hasServer()) {
            return ToolResult.error("当前会话未绑定服务器。请先在「设置-服务器」添加服务器，并在会话中选择目标服务器。");
        }
        Path source;
        try {
            // 强制限定在工作区内：防止把本机任意敏感文件（私钥、口令文件）传到远端
            source = ctx.resolve(localPath);
        } catch (RuntimeException e) {
            return ToolResult.error("本地路径非法：" + e.getMessage());
        }
        if (!Files.isRegularFile(source)) {
            return ToolResult.error("本地文件不存在或不是普通文件：" + localPath);
        }
        byte[] data;
        try {
            long size = Files.size(source);
            if (size > MAX_UPLOAD_BYTES) {
                return ToolResult.error("文件过大（" + size + " 字节），单次上传上限为 " + MAX_UPLOAD_BYTES + " 字节");
            }
            data = Files.readAllBytes(source);
        } catch (Exception e) {
            return ToolResult.error("读取本地文件失败：" + e.getMessage());
        }
        boolean backup =
                args == null || args.get("backup") == null || args.get("backup").asBoolean(true);

        Long logId = audit.begin(
                ctx.sessionId(),
                ctx.serverId(),
                serverNameOf(ctx),
                "upload " + localPath + " → " + remotePath,
                RemoteRisk.CHANGE);
        try {
            SshSessionManager.ExecResult result = sessions.upload(ctx, data, remotePath, backup);
            audit.finish(logId, result.exitCode(), result.output(), result.durationMs());
            if (result.exitCode() != 0) {
                return ToolResult.error("上传失败（退出码 " + result.exitCode() + "）：" + result.output());
            }
            return ToolResult.ok("已上传 " + localPath + " → " + remotePath + "（" + data.length + " 字节）"
                    + (backup ? "\n远端原文件已备份（见审计日志）" : "\n注意：本次未备份远端原文件"));
        } catch (Exception e) {
            audit.fail(logId, e.getMessage());
            return ToolResult.error("远程上传失败：" + e.getMessage());
        }
    }

    private String serverNameOf(ToolContext ctx) {
        try {
            return sessions.serverNameOf(ctx.serverId());
        } catch (Exception e) {
            return null;
        }
    }

    /** 供未来支持二进制内容时使用（保留：目前一律按字节读取）。 */
    static byte[] bytesOf(String text) {
        return text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    }
}
