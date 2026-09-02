package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** 只读工具：列出工作区目录内容。 */
@Component
public class ListFilesTool implements Tool {

    private static final int MAX_ENTRIES = 400;

    @Override
    public String name() {
        return "list_files";
    }

    @Override
    public String description() {
        return "列出工作区内目录的文件与子目录（相对路径）。recursive=true 时递归列出（自动跳过 .git/node_modules/target 等目录）。";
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
                Map.of(
                        "path",
                        Map.of("type", "string", "description", "相对路径，缺省为工作区根目录"),
                        "recursive",
                        Map.of("type", "boolean", "description", "是否递归列出，默认 false")),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = args != null && args.get("path") != null ? args.get("path").asText("") : "";
        boolean recursive = args != null
                && args.get("recursive") != null
                && args.get("recursive").asBoolean(false);
        try {
            Path dir = ctx.resolve(rel);
            if (!Files.isDirectory(dir)) {
                return ToolResult.error("目录不存在: " + rel);
            }
            StringBuilder sb = new StringBuilder();
            int count = 0;
            try (Stream<Path> stream = recursive ? Files.walk(dir) : Files.list(dir)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    if (count >= MAX_ENTRIES) {
                        sb.append("…（条目过多，仅列出前 ").append(MAX_ENTRIES).append(" 个）\n");
                        break;
                    }
                    if (!recursive && p.equals(dir)) continue;
                    Path relPath = dir.relativize(p);
                    // 递归时跳过噪音目录
                    if (recursive) {
                        boolean underNoise = false;
                        for (Path part : relPath) {
                            if (ToolFs.isNoiseDir(dir.resolve(part))) {
                                underNoise = true;
                                break;
                            }
                        }
                        if (underNoise) continue;
                    }
                    boolean isDir = Files.isDirectory(p);
                    sb.append(isDir ? "[dir]  " : "       ")
                            .append(relPath.toString().replace('\\', '/'))
                            .append(isDir ? "/" : "")
                            .append('\n');
                    count++;
                }
            }
            if (count == 0) sb.append("（空目录）\n");
            return ToolResult.ok("目录 " + rel + " 内容：\n" + sb);
        } catch (IllegalStateException | IOException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
