package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：在工作区内创建或覆盖文本文件。
 *
 * <p>这是「新建文件」的唯一入口：修改已有文件请优先用 {@code edit_file} / {@code edit_lines}，
 * 避免整文件重写把未预期的内容覆盖掉。默认 {@code overwrite=false}，目标已存在时直接拒绝。
 *
 * <p>覆盖已有文件前会先按 {@link ToolFs#readText} 校验其可读性（非二进制、严格 UTF-8），
 * 防止模型把 GBK/UTF-16 或二进制文件按 UTF-8 写回造成永久损坏。写入走原子替换。
 */
@Component
public class WriteFileTool implements Tool {

    private static final long MAX_BYTES = 1024L * 1024;

    /** 审批预览最多显示的行数。 */
    private static final int PREVIEW_MAX_LINES = 120;

    @Override
    public String name() {
        return "write_file";
    }

    @Override
    public String description() {
        return "在工作区创建或覆盖文本文件（UTF-8，自动创建父目录）。默认 overwrite=false，"
                + "此时目标已存在会拒绝；仅当确实需要整文件重写时才设置 overwrite=true。"
                + "只是局部修改已有文件时，请优先用 edit_file 或 edit_lines。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "path", Map.of("type", "string", "description", "相对工作区根目录的文件路径（父目录会自动创建）"),
                        "content", Map.of("type", "string", "description", "文件的完整内容（UTF-8）"),
                        "overwrite", Map.of("type", "boolean", "description", "目标已存在时是否覆盖，默认 false")),
                "required",
                List.of("path", "content"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        JsonNode contentNode = args == null ? null : args.get("content");
        if (contentNode == null || contentNode.isNull()) {
            return ToolResult.error("缺少参数: content");
        }
        String content = contentNode.asText();
        boolean overwrite =
                args.get("overwrite") != null && args.get("overwrite").asBoolean(false);
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            return ToolResult.error("内容过大（" + bytes.length + " 字节），超过 " + MAX_BYTES + " 字节限制");
        }
        try {
            Path file = ctx.resolve(rel);
            if (Files.isDirectory(file)) {
                return ToolResult.error("目标路径是目录，不能写入文件内容: " + rel);
            }
            boolean exists = Files.exists(file);
            if (exists && !overwrite) {
                return ToolResult.error(
                        "文件已存在，如需整文件覆盖请设置 overwrite=true；" + "若只是局部修改，请改用 edit_file 或 edit_lines: " + rel);
            }
            if (exists) {
                // 覆盖前校验：非 UTF-8 / 二进制文件直接拒绝，避免写坏原文件
                ToolFs.readText(file, MAX_BYTES);
            }
            ToolFs.writeTextAtomic(file, content);
            long lines = ToolFs.splitLines(content).size();
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            return ToolResult.ok(
                    (exists ? "已覆盖 " : "已创建 ") + shortPath + "（" + lines + " 行 / " + bytes.length + " 字节）");
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String rel = requireText(args, "path");
            JsonNode contentNode = args == null ? null : args.get("content");
            if (contentNode == null || contentNode.isNull()) {
                return null;
            }
            Path file = ctx.resolve(rel);
            String oldText = Files.isRegularFile(file) ? ToolFs.readText(file, MAX_BYTES) : "";
            String head = rel + (Files.isRegularFile(file) ? "（覆盖已有文件）" : "（新建文件）");
            return head + "\n" + ToolFs.previewDiff(oldText, contentNode.asText(), rel, 3, PREVIEW_MAX_LINES);
        } catch (Exception e) {
            return null;
        }
    }
}
