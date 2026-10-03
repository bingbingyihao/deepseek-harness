package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：移动 / 重命名工作区内的文件或目录。
 *
 * <p>高频场景：Java 类改包、文件改名。目标已存在时默认拒绝，需显式 {@code overwrite=true}；
 * 「文件与目录同名冲突」始终拒绝（不覆盖目录，避免误删整棵子树）。
 * 移动目录时源目录必须与目标位于同一工作区内（由 {@link ToolContext#resolve} 保证）。
 */
@Component
public class MovePathTool implements Tool {

    @Override
    public String name() {
        return "move_path";
    }

    @Override
    public String description() {
        return "移动或重命名工作区内的文件/目录（from → to，相对工作区根目录）。父目录会自动创建。" + "目标已存在时默认拒绝，需显式 overwrite=true 才覆盖同名文件（同名目录冲突始终拒绝）。";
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
                        "from", Map.of("type", "string", "description", "源路径（相对工作区根目录）"),
                        "to", Map.of("type", "string", "description", "目标路径（相对工作区根目录）"),
                        "overwrite", Map.of("type", "boolean", "description", "目标文件已存在时是否覆盖，默认 false")),
                "required",
                List.of("from", "to"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String from = requireText(args, "from");
        String to = requireText(args, "to");
        boolean overwrite = args != null
                && args.get("overwrite") != null
                && args.get("overwrite").asBoolean(false);
        try {
            Path source = ctx.resolve(from);
            Path target = ctx.resolve(to);
            if (source.equals(target)) {
                return ToolResult.error("源路径与目标路径相同: " + from);
            }
            if (!Files.exists(source)) {
                return ToolResult.error("源路径不存在: " + from);
            }
            boolean sourceIsDir = Files.isDirectory(source);
            if (Files.exists(target)) {
                if (Files.isDirectory(target)) {
                    return ToolResult.error("目标已存在同名目录，拒绝覆盖: " + to);
                }
                if (!overwrite) {
                    return ToolResult.error("目标已存在，如需覆盖请设置 overwrite=true: " + to);
                }
                if (sourceIsDir) {
                    return ToolResult.error("目录不能覆盖同名文件: " + to);
                }
            }
            // 目录移动前校验目标不在源目录内部（否则会自我嵌套）
            if (sourceIsDir && target.startsWith(source)) {
                return ToolResult.error("目标路径位于源目录内部，无法移动: " + to);
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                return ToolResult.error("移动失败: " + e.getMessage());
            }
            String kind = sourceIsDir ? "目录" : "文件";
            return ToolResult.ok("已移动" + kind + "：" + from + " → " + to);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String from = requireText(args, "from");
            String to = requireText(args, "to");
            boolean overwrite = args != null
                    && args.get("overwrite") != null
                    && args.get("overwrite").asBoolean(false);
            String note = Files.exists(ctx.resolve(to)) ? (overwrite ? "（将覆盖已存在的同名文件）" : "（目标已存在，会被拒绝）") : "";
            return "移动/重命名：" + from + " → " + to + note;
        } catch (Exception e) {
            return null;
        }
    }
}
