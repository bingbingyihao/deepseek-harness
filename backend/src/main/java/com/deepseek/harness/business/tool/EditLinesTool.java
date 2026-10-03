package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：按行号编辑工作区文件。
 *
 * <p>行号语义统一为 <b>1-based 闭区间</b>：
 * <ul>
 *   <li>{@code replace}：用 new_text 替换 [start_line, end_line]（end_line 缺省 = start_line）；
 *   <li>{@code delete}：删除 [start_line, end_line]，忽略 new_text；
 *   <li>{@code insert_before} / {@code insert_after}：在指定行之前/之后插入 new_text（忽略 end_line）。
 * </ul>
 *
 * <p>工程约束（避免破坏现有文件）：
 * <ul>
 *   <li>行尾符保持原文件风格（CRLF 不会被改成 LF），且保留「原文件是否有尾行尾符」；
 *   <li>new_text 内部换行按原文件的行尾符重写，防止混入 LF 造成整文件 diff 变红；
 *   <li>行号越界时返回明确错误并附带文件总行数，便于模型自纠。
 * </ul>
 */
@Component
public class EditLinesTool implements Tool {

    private static final long MAX_BYTES = 1024L * 1024;

    private static final int PREVIEW_MAX_LINES = 120;

    private static final Set<String> MODES = Set.of("replace", "delete", "insert_before", "insert_after");

    @Override
    public String name() {
        return "edit_lines";
    }

    @Override
    public String description() {
        return "按行号编辑工作区文件（行号 1-based 闭区间）。mode=replace 用 new_text 替换 [start_line, end_line]"
                + "（end_line 缺省为 start_line）；mode=delete 删除该区间；mode=insert_before / insert_after 在指定行"
                + "之前/之后插入 new_text。适合整段函数替换、删行、插行等字符串替换难以唯一表述的场合。"
                + "行尾符保持原文件风格（CRLF 不变）。建议先用 read_file 确认行号。";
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
                Map.ofEntries(
                        Map.entry("path", Map.of("type", "string", "description", "相对工作区根目录的文件路径")),
                        Map.entry("start_line", Map.of("type", "integer", "description", "起始行号（1-based，含）")),
                        Map.entry(
                                "end_line",
                                Map.of("type", "integer", "description", "结束行号（1-based，含）；缺省等于 start_line")),
                        Map.entry(
                                "mode",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "replace（默认）/ delete / insert_before / insert_after")),
                        Map.entry(
                                "new_text",
                                Map.of("type", "string", "description", "新内容（replace / insert_* 必填）；内部换行会自动适配文件的行尾符"))),
                "required",
                List.of("path", "start_line"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        String mode = text(args, "mode");
        mode = mode == null || mode.isBlank() ? "replace" : mode.trim();
        if (!MODES.contains(mode)) {
            return ToolResult.error("mode 不合法: " + mode + "（可用 replace / delete / insert_before / insert_after）");
        }
        JsonNode startNode = args == null ? null : args.get("start_line");
        if (startNode == null || !startNode.isNumber()) {
            return ToolResult.error("缺少参数: start_line（1-based 行号）");
        }
        int startLine = startNode.asInt();
        if (startLine < 1) {
            return ToolResult.error("start_line 必须 ≥ 1（1-based 行号）");
        }
        boolean insertMode = "insert_before".equals(mode) || "insert_after".equals(mode);
        boolean deleteMode = "delete".equals(mode);

        String newText = text(args, "new_text");
        if (!deleteMode && newText == null) {
            return ToolResult.error("缺少参数: new_text（" + mode + " 模式必填）");
        }

        try {
            Path file = ctx.resolve(rel);
            String content = ToolFs.readText(file, MAX_BYTES);
            String eol = ToolFs.dominantEol(content);
            boolean tailEol = ToolFs.endsWithEol(content);
            List<String> lines = new ArrayList<>(ToolFs.splitLines(content));
            int total = lines.size();

            if (total == 0) {
                return ToolResult.error("文件为空（0 行），无法按行编辑；如需写入内容请用 write_file: " + rel);
            }

            int endLine = startLine;
            if (!insertMode) {
                JsonNode endNode = args == null ? null : args.get("end_line");
                if (endNode != null && endNode.isNumber()) {
                    endLine = endNode.asInt();
                }
                if (endLine < startLine) {
                    return ToolResult.error("end_line（" + endLine + "）不能小于 start_line（" + startLine + "）");
                }
            }
            int upperBound = insertMode ? total : endLine;
            if (startLine > total || upperBound > total) {
                return ToolResult.error("行号超出范围：请求 " + startLine + (upperBound == startLine ? "" : "-" + upperBound)
                        + "，该文件共 " + total + " 行（1-based）");
            }

            List<String> block = newText == null ? new ArrayList<>() : ToolFs.splitLines(normalizeEol(newText, eol));
            String summary;
            if ("replace".equals(mode)) {
                lines.subList(startLine - 1, endLine).clear();
                lines.addAll(startLine - 1, block);
                summary = "已替换第 " + startLine + (endLine == startLine ? "" : "-" + endLine) + " 行（"
                        + (endLine - startLine + 1) + " 行 → " + block.size() + " 行）";
            } else if (deleteMode) {
                lines.subList(startLine - 1, endLine).clear();
                summary = "已删除第 " + startLine + (endLine == startLine ? "" : "-" + endLine) + " 行（共 "
                        + (endLine - startLine + 1) + " 行）";
            } else {
                int index = "insert_before".equals(mode) ? startLine - 1 : startLine;
                lines.addAll(index, block);
                summary = "已在第 " + startLine + " 行" + ("insert_before".equals(mode) ? "之前" : "之后") + "插入 "
                        + block.size() + " 行";
            }

            String updated = ToolFs.joinLines(lines, eol);
            if (tailEol) {
                updated = updated + eol;
            }
            ToolFs.writeTextAtomic(file, updated);
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            return ToolResult.ok(
                    summary + "：" + shortPath + "（现有 " + lines.size() + " 行，行尾符保持 " + describeEol(eol) + "）");
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String rel = requireText(args, "path");
            String mode = text(args, "mode");
            mode = mode == null || mode.isBlank() ? "replace" : mode.trim();
            Path file = ctx.resolve(rel);
            String content = ToolFs.readText(file, MAX_BYTES);
            String eol = ToolFs.dominantEol(content);
            boolean tailEol = ToolFs.endsWithEol(content);
            List<String> lines = new ArrayList<>(ToolFs.splitLines(content));
            int total = lines.size();
            JsonNode startNode = args == null ? null : args.get("start_line");
            if (startNode == null || !startNode.isNumber()) {
                return null;
            }
            int startLine = startNode.asInt();
            boolean insertMode = "insert_before".equals(mode) || "insert_after".equals(mode);
            int endLine = startLine;
            JsonNode endNode = args == null ? null : args.get("end_line");
            if (!insertMode && endNode != null && endNode.isNumber()) {
                endLine = endNode.asInt();
            }
            if (startLine < 1 || startLine > total || endLine > total || endLine < startLine) {
                return "行号超出范围：请求 " + startLine + "-" + endLine + "，该文件共 " + total + " 行（1-based）";
            }
            String newText = text(args, "new_text");
            List<String> block = newText == null ? new ArrayList<>() : ToolFs.splitLines(normalizeEol(newText, eol));
            if ("replace".equals(mode)) {
                lines.subList(startLine - 1, endLine).clear();
                lines.addAll(startLine - 1, block);
            } else if ("delete".equals(mode)) {
                lines.subList(startLine - 1, endLine).clear();
            } else {
                int index = "insert_before".equals(mode) ? startLine - 1 : startLine;
                lines.addAll(index, block);
            }
            String updated = ToolFs.joinLines(lines, eol);
            if (tailEol) {
                updated = updated + eol;
            }
            return rel + "（mode=" + mode + "，行号 " + startLine + "-" + endLine + "）\n"
                    + ToolFs.previewDiff(content, updated, rel, 3, PREVIEW_MAX_LINES);
        } catch (Exception e) {
            return null;
        }
    }

    /** 把新文本内部的换行统一成目标文件的 EOL（防止混入 LF 破坏原有 CRLF 风格）。 */
    private static String normalizeEol(String text, String eol) {
        String unified = text.replace("\r\n", "\n").replace('\r', '\n');
        return "\n".equals(eol) ? unified : unified.replace("\n", eol);
    }

    private static String describeEol(String eol) {
        return switch (eol) {
            case "\r\n" -> "CRLF";
            case "\r" -> "CR";
            default -> "LF";
        };
    }

    /** 读取可选字符串参数（缺失返回 null）。 */
    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
