package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：一次提交多处编辑，全有或全无。
 *
 * <p>解决的问题：模型连续多次调用 {@code edit_file} 时，若中间某次失败，文件会停在「改了一半」的状态。
 * 本工具先把所有编辑在内存中应用并校验（每处 old_text 必须唯一命中、路径合法、大小不超限），
 * 全部通过后才逐个原子落盘；任一处失败则整体放弃，不产生任何写入。
 *
 * <p>同一文件的多个编辑按数组顺序依次应用（后一个能看到前一个的结果），因此可表达
 * 「先改 A 再改 B」这类依赖关系。
 */
@Component
@Slf4j
public class ApplyPatchTool implements Tool {

    private static final long MAX_BYTES = 1024L * 1024;

    /** 单次允许的编辑条数上限。 */
    private static final int MAX_EDITS = 50;

    @Override
    public String name() {
        return "apply_patch";
    }

    @Override
    public String description() {
        return "一次性提交多处文件编辑（edits 数组，每项 {path, old_text, new_text}），全部校验通过才落盘，"
                + "任一处失败则整体不做改动（避免改到一半留下半成品）。同一文件的多处编辑按数组顺序依次应用。"
                + "适用场景：一次修复多处、重命名多处引用等；单处小改动直接用 edit_file 或 edit_lines 更简单。"
                + "每个 old_text 必须在其文件内唯一出现。";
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
                        "edits",
                        Map.of(
                                "type",
                                "array",
                                "description",
                                "编辑列表，按顺序应用；任一项失败则整体不落盘",
                                "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "path", Map.of("type", "string", "description", "相对工作区根目录的文件路径"),
                                                "old_text", Map.of("type", "string", "description", "待替换的原文（须唯一出现）"),
                                                "new_text", Map.of("type", "string", "description", "替换后的新文本")),
                                        "required",
                                        List.of("path", "old_text", "new_text"),
                                        "additionalProperties",
                                        false))),
                "required",
                List.of("edits"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        JsonNode editsNode = args == null ? null : args.get("edits");
        if (editsNode == null || !editsNode.isArray() || editsNode.isEmpty()) {
            return ToolResult.error("edits 必须是非空数组，每项为 {path, old_text, new_text}");
        }
        if (editsNode.size() > MAX_EDITS) {
            return ToolResult.error("单次编辑条数过多（" + editsNode.size() + "），上限 " + MAX_EDITS);
        }
        try {
            // 按文件归并：保留「同一文件内编辑的先后顺序」，同时记录首次出现的文件次序
            Map<Path, List<String[]>> byFile = new LinkedHashMap<>();
            List<Path> order = new ArrayList<>();
            for (int i = 0; i < editsNode.size(); i++) {
                JsonNode edit = editsNode.get(i);
                if (edit == null || !edit.isObject()) {
                    return ToolResult.error("edits[" + i + "] 不是对象，应为 {path, old_text, new_text}");
                }
                String rel = requireText(edit, "path");
                String oldText = requireText(edit, "old_text");
                String newText = requireText(edit, "new_text");
                if (oldText.isEmpty()) {
                    return ToolResult.error("edits[" + i + "] 的 old_text 不能为空");
                }
                Path file = ctx.resolve(rel);
                if (!Files.isRegularFile(file)) {
                    return ToolResult.error("edits[" + i + "] 目标文件不存在: " + rel);
                }
                if (!byFile.containsKey(file)) {
                    byFile.put(file, new ArrayList<>());
                    order.add(file);
                }
                byFile.get(file).add(new String[] {oldText, newText});
            }

            // 先在内存中逐个文件应用全部编辑；任一处失败立即返回，不写任何文件。
            // 同时保留原始内容，供落盘中途失败时回滚（维持「全有或全无」语义）
            Map<Path, String> updatedTexts = new LinkedHashMap<>();
            Map<Path, String> originalTexts = new LinkedHashMap<>();
            for (Path file : order) {
                String content = ToolFs.readText(file, MAX_BYTES);
                originalTexts.put(file, content);
                for (String[] edit : byFile.get(file)) {
                    String oldText = edit[0];
                    String newText = edit[1];
                    int index = content.indexOf(oldText);
                    if (index < 0) {
                        return ToolResult.error("未在 " + ToolFs.displayPath(ctx.root(), file) + " 中找到匹配的 old_text："
                                + abbreviate(oldText) + "（本次未做任何改动）");
                    }
                    if (content.indexOf(oldText, index + oldText.length()) >= 0) {
                        return ToolResult.error("old_text 在 " + ToolFs.displayPath(ctx.root(), file)
                                + " 中出现多次，请提供更多上下文使其唯一：" + abbreviate(oldText) + "（本次未做任何改动）");
                    }
                    content = content.substring(0, index) + newText + content.substring(index + oldText.length());
                }
                if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES) {
                    return ToolResult.error("编辑后内容过大，超过 " + MAX_BYTES + " 字节限制: " + ToolFs.displayPath(ctx.root(), file)
                            + "（本次未做任何改动）");
                }
                updatedTexts.put(file, content);
            }

            // 全部校验通过：逐个原子落盘。落盘阶段任何异常都回滚已写入的文件，
            // 保证「全有或全无」的承诺与提示文案一致（此前失败时会谎报「未做任何改动」）
            List<Path> written = new ArrayList<>();
            try {
                for (Path file : order) {
                    ToolFs.writeTextAtomic(file, updatedTexts.get(file));
                    written.add(file);
                }
            } catch (IllegalStateException | IOException | IllegalArgumentException e) {
                return ToolResult.error(rollback(ctx, originalTexts, written, e.getMessage()));
            }
            StringBuilder sb = new StringBuilder("已完成 " + editsNode.size() + " 处编辑，涉及 " + order.size() + " 个文件：\n");
            for (Path file : order) {
                sb.append("- ")
                        .append(ToolFs.displayPath(ctx.root(), file))
                        .append("（")
                        .append(byFile.get(file).size())
                        .append(" 处）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            // 内存校验阶段失败：确实未落盘
            return ToolResult.error(e.getMessage() + "（本次未做任何改动）");
        }
    }

    /**
     * 落盘阶段失败后的回滚：把已写入的文件恢复为原内容。
     *
     * <p>回滚本身也可能失败（如磁盘已满），此时如实汇报「哪些文件已被改动」，
     * 不再使用「未做任何改动」这类会误导模型后续决策的措辞。
     */
    private String rollback(ToolContext ctx, Map<Path, String> originalTexts, List<Path> written, String cause) {
        List<String> failed = new ArrayList<>();
        for (Path file : written) {
            try {
                ToolFs.writeTextAtomic(file, originalTexts.get(file));
            } catch (IOException | RuntimeException e) {
                failed.add(ToolFs.displayPath(ctx.root(), file));
                log.warn("apply_patch 回滚失败: {}", file, e);
            }
        }
        if (failed.isEmpty()) {
            return "写入失败：" + cause + "（已回滚全部已写入文件，本次未做任何改动）";
        }
        return "写入失败：" + cause + "；回滚未完全成功，以下文件可能停留在已修改状态，请人工核对其内容：" + String.join("、", failed);
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            JsonNode editsNode = args == null ? null : args.get("edits");
            if (editsNode == null || !editsNode.isArray() || editsNode.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder("将进行 " + editsNode.size() + " 处编辑（全部成功才会落盘）：\n");
            int shown = 0;
            for (JsonNode edit : editsNode) {
                if (shown++ >= 20) {
                    sb.append("…（预览仅显示前 20 处）\n");
                    break;
                }
                String rel = edit.path("path").asText("");
                String oldText = edit.path("old_text").asText("");
                String newText = edit.path("new_text").asText("");
                sb.append("\n[").append(shown).append("] ").append(rel).append('\n');
                for (String line : ToolFs.splitLines(oldText)) {
                    sb.append("- ").append(line).append('\n');
                }
                for (String line : ToolFs.splitLines(newText)) {
                    sb.append("+ ").append(line).append('\n');
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String abbreviate(String text) {
        String flat = text.replace("\r", "").replace("\n", "\\n");
        return flat.length() > 60 ? flat.substring(0, 60) + "…" : flat;
    }
}
