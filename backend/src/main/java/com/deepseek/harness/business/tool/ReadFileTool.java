package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 只读工具：读取工作区内文本文件。 */
@Component
public class ReadFileTool implements Tool {

    private static final long MAX_BYTES = 512L * 1024;
    private static final int MAX_CHARS = 40_000;

    /** 默认返回行数上限：文件更长时只返回前 N 行并提示剩余量，避免一次性灌爆上下文。 */
    private static final int DEFAULT_LIMIT = 2000;

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "读取工作区内文本文件。默认带行号（1-based），便于配合 edit_lines 按行编辑。"
                + "大文件请用 offset/limit 分段读取（如 offset=800&limit=200 读第 800-999 行）；"
                + "返回末尾会给出总行数与剩余行数提示。参数 path 为相对工作区根目录的路径（如 src/main/java/Foo.java）。";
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
                        "path", Map.of("type", "string", "description", "相对工作区根目录的文件路径"),
                        "offset", Map.of("type", "integer", "description", "起始行号（1-based），缺省 1"),
                        "limit", Map.of("type", "integer", "description", "读取行数上限，缺省 " + DEFAULT_LIMIT),
                        "with_line_numbers",
                                Map.of("type", "boolean", "description", "是否返回行号（默认 true）；仅在需要原文整体复制时设为 false")),
                "required",
                java.util.List.of("path"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        int offset = intArg(args, "offset", 1);
        int limit = intArg(args, "limit", DEFAULT_LIMIT);
        boolean withLineNumbers = !(args != null
                && args.get("with_line_numbers") != null
                && !args.get("with_line_numbers").asBoolean(true));
        if (offset < 1) {
            return ToolResult.error("offset 必须 ≥ 1（1-based 行号）");
        }
        if (limit < 1) {
            return ToolResult.error("limit 必须 ≥ 1");
        }
        try {
            Path file = ctx.resolve(rel);
            String content = ToolFs.readText(file, MAX_BYTES);
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            boolean binary = !ToolFs.isProbablyText(file);
            String eol = ToolFs.dominantEol(content);
            List<String> all = ToolFs.splitLines(content);

            if (all.isEmpty()) {
                return ToolResult.ok("文件 " + shortPath + " 为空（0 行，换行符 " + describeEol(eol) + "）");
            }
            if (offset > all.size()) {
                return ToolResult.error("offset " + offset + " 超出范围，该文件共 " + all.size() + " 行（1-based）");
            }
            int from = offset - 1;
            int to = Math.min(from + limit, all.size());
            List<String> page = all.subList(from, to);

            StringBuilder sb = new StringBuilder();
            sb.append("文件 ")
                    .append(shortPath)
                    .append("（共 ")
                    .append(all.size())
                    .append(" 行")
                    .append(binary ? "" : "，换行符 " + describeEol(eol))
                    .append("），显示第 ")
                    .append(offset)
                    .append('-')
                    .append(to)
                    .append(" 行：\n");
            String body = withLineNumbers ? ToolFs.withLineNumbers(page, offset) : ToolFs.joinLines(page, "\n");
            int remaining = all.size() - to;
            if (body.length() > MAX_CHARS) {
                // 单页内容仍过长：按字符截断，并提示可改用更小的 limit/offset 继续
                body = body.substring(0, MAX_CHARS);
                sb.append(body).append("\n…（本页内容过长已截断，请用更小的 limit 或更大的 offset 继续读取）\n");
                return ToolResult.ok(sb.toString());
            }
            sb.append(body).append('\n');
            if (remaining > 0) {
                sb.append("…（还有 ")
                        .append(remaining)
                        .append(" 行未显示，可继续 offset=")
                        .append(to + 1)
                        .append(" 读取）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    /** 读取可选整型参数（缺失/非法时取默认值）。 */
    private static int intArg(JsonNode args, String field, int defaultValue) {
        JsonNode node = args == null ? null : args.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return node.isNumber() ? node.asInt() : defaultValue;
    }

    /** 换行符风格的展示文本。 */
    private static String describeEol(String eol) {
        return switch (eol) {
            case "\r\n" -> "CRLF";
            case "\r" -> "CR";
            default -> "LF";
        };
    }
}
