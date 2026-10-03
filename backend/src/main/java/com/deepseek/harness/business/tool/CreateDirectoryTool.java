package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：在工作区内创建目录（含多级父目录）。
 *
 * <p>与其他写工具一样受 {@link ToolContext#resolve} 的工作区边界与符号链接逃逸防护约束。
 * 目标已存在且为目录时视为成功（幂等），不会报错；目标已存在但是文件时拒绝。
 */
@Component
public class CreateDirectoryTool implements Tool {

    @Override
    public String name() {
        return "create_directory";
    }

    @Override
    public String description() {
        return "在工作区内创建目录（相对工作区根目录），多级父目录会自动创建。目标已存在且为目录时视为成功（幂等）；" + "目标已存在但是文件时拒绝。";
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
                Map.of("path", Map.of("type", "string", "description", "要创建的目录（相对工作区根目录）")),
                "required",
                List.of("path"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        if (rel.isBlank() || ".".equals(rel.trim())) {
            return ToolResult.error("path 不能为空");
        }
        try {
            Path dir = ctx.resolve(rel);
            if (Files.isRegularFile(dir)) {
                return ToolResult.error("目标路径已存在同名文件，无法创建目录: " + rel);
            }
            if (Files.isDirectory(dir)) {
                return ToolResult.ok("目录已存在，无需创建：" + rel);
            }
            Files.createDirectories(dir);
            return ToolResult.ok("已创建目录：" + rel);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String rel = requireText(args, "path");
            return "创建目录：" + rel + (Files.isDirectory(ctx.resolve(rel)) ? "（已存在，幂等成功）" : "");
        } catch (Exception e) {
            return null;
        }
    }
}
