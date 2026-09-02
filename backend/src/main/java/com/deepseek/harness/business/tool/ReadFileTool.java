package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 只读工具：读取工作区内文本文件。 */
@Component
public class ReadFileTool implements Tool {

    private static final long MAX_BYTES = 512L * 1024;
    private static final int MAX_CHARS = 40_000;

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "读取工作区内文本文件的内容。参数 path 为相对工作区根目录的路径（如 src/main/java/Foo.java）。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_READ;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of("path", Map.of("type", "string", "description", "相对工作区根目录的文件路径")),
                "required",
                java.util.List.of("path"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        try {
            Path file = ctx.resolve(rel);
            String content = ToolFs.readText(file, MAX_BYTES);
            if (content.length() > MAX_CHARS) {
                content = content.substring(0, MAX_CHARS) + "\n…（内容过长，已截断）";
            }
            return ToolResult.ok(content);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
