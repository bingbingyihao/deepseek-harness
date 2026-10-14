package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 写操作工具：在工作区文件内做字符串替换（旧文本 → 新文本）。 */
@Component
public class EditFileTool implements Tool {

    private static final long MAX_BYTES = 1024L * 1024;

    @Override
    public String name() {
        return "edit_file";
    }

    @Override
    public String description() {
        return "修改工作区内文本文件：把 old_text（须在文件中出现且唯一）替换为 new_text。" + "old_text 需带上足够的上下文以便唯一匹配；改动后返回新的文件摘要。";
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
                        "path",
                        Map.of("type", "string", "description", "相对工作区根目录的文件路径"),
                        "old_text",
                        Map.of("type", "string", "description", "待替换的原文（需唯一出现）"),
                        "new_text",
                        Map.of("type", "string", "description", "替换后的新文本")),
                "required",
                java.util.List.of("path", "old_text", "new_text"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String path = requireText(args, "path");
        String oldText = requireText(args, "old_text");
        String newText = requireText(args, "new_text");
        if (oldText.isEmpty()) {
            return ToolResult.error("old_text 不能为空");
        }
        try {
            Path file = ctx.resolve(path);
            String content = ToolFs.readText(file, MAX_BYTES);

            int index = content.indexOf(oldText);
            if (index < 0) {
                return ToolResult.error("未在文件中找到匹配的 old_text，请核对内容后重试");
            }
            if (content.indexOf(oldText, index + oldText.length()) >= 0) {
                return ToolResult.error("old_text 在文件中出现多次，请提供更多上下文使其唯一");
            }
            String updated = content.substring(0, index) + newText + content.substring(index + oldText.length());
            // 走统一原子写（临时文件 + ATOMIC_MOVE）：避免写一半崩溃留下截断文件，与
            // write_file / edit_lines / apply_patch 保持一致
            ToolFs.writeTextAtomic(file, updated);

            String head = updated.replace("\r", "").lines().findFirst().orElse("");
            String shortPath = ctx.root().relativize(file).toString().replace('\\', '/');
            return ToolResult.ok("已修改 " + shortPath + "（替换 " + oldText.length() + " 字符 → " + newText.length()
                    + " 字符）。\n文件首行：" + head);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    /**
     * 审批预览：在内存中模拟替换并输出简版 diff（只读，不落盘）。
     *
     * <p>找不到匹配或匹配不唯一时，直接在预览里说明原因——用户可以在批准前就发现「这次改动会失败」。
     */
    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String path = requireText(args, "path");
            String oldText = requireText(args, "old_text");
            String newText = requireText(args, "new_text");
            Path file = ctx.resolve(path);
            String content = ToolFs.readText(file, MAX_BYTES);
            int index = content.indexOf(oldText);
            if (index < 0) {
                return path + "：未找到匹配的 old_text，执行会被拒绝";
            }
            if (content.indexOf(oldText, index + oldText.length()) >= 0) {
                return path + "：old_text 出现多次，执行会被拒绝（请提供更多上下文使其唯一）";
            }
            String updated = content.substring(0, index) + newText + content.substring(index + oldText.length());
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            return shortPath + "\n" + ToolFs.previewDiff(content, updated, shortPath, 3, 120);
        } catch (Exception e) {
            return null;
        }
    }
}
