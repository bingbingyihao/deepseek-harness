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

    /**
     * 单次写入的建议上限：超过时在结果里提示改用 append 分段写。
     *
     * <p>这个值远小于 {@link #MAX_BYTES}（文件总大小上限），因为一次把几十 KB 内容塞进工具参数
     * 会同时推高三处开销：模型输出 token、工具调用记录的落库体积、SSE 事件回放体积。
     * 分段写入把单次体积压回安全区，也避免「一次输出过长」导致整轮中断。
     */
    private static final long CHUNK_HINT_BYTES = 32 * 1024;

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
                + "只是局部修改已有文件时，请优先用 edit_file 或 edit_lines。"
                + "内容较多（超过约 32KB）时请分多次写入：第一次正常调用，之后传 append=true 逐段追加，"
                + "避免单次参数过大导致调用失败或中断。";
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
                        "content", Map.of("type", "string", "description", "本次写入的内容（UTF-8）"),
                        "overwrite", Map.of("type", "boolean", "description", "目标已存在时是否整文件覆盖，默认 false"),
                        "append",
                                Map.of(
                                        "type",
                                        "boolean",
                                        "description",
                                        "是否追加到文件末尾（默认 false）。分段写大文件时：第一次正常写入，后续传 append=true 逐段追加")),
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
        boolean append = args.get("append") != null && args.get("append").asBoolean(false);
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
            if (append) {
                return appendTo(ctx, file, rel, content, bytes.length);
            }
            if (exists && !overwrite) {
                return ToolResult.error("文件已存在，如需整文件覆盖请设置 overwrite=true；" + "若只是局部修改，请改用 edit_file 或 edit_lines；"
                        + "若要在此文件末尾继续追加内容（分段写大文件），请设置 append=true: " + rel);
            }
            if (exists) {
                // 覆盖前校验：非 UTF-8 / 二进制文件直接拒绝，避免写坏原文件
                ToolFs.readText(file, MAX_BYTES);
            }
            ToolFs.writeTextAtomic(file, content);
            long lines = ToolFs.splitLines(content).size();
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            return ToolResult.ok((exists ? "已覆盖 " : "已创建 ") + shortPath + "（" + lines + " 行 / " + bytes.length + " 字节）"
                    + chunkHint(bytes.length));
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    /**
     * 追写到文件末尾（分段写大文件用）。
     *
     * <p>先读出现有内容再整体原子写回，而不是 {@code Files.write(APPEND)}：后者一旦中途失败会留下半截内容，
     * 且无法在追加前校验原文件是否为可读 UTF-8（避免把二进制/GBK 文件追加坏）。
     * 代价是每次追加都要重读整个文件，但文件上限 {@link #MAX_BYTES}=1MB，可接受。
     *
     * <p>追加时不自动补换行：模型可能正在跨段拼一个长字符串，替它插入换行会破坏内容。
     * 需要在段间换行时由模型自己在 content 开头/结尾带上。
     */
    private ToolResult appendTo(ToolContext ctx, Path file, String rel, String content, int bytes) throws IOException {
        if (!Files.exists(file)) {
            // 首次追加即创建：省去模型先发一次空 write_file 的往返
            ToolFs.writeTextAtomic(file, content);
            String shortPath = ToolFs.displayPath(ctx.root(), file);
            return ToolResult.ok("已创建 " + shortPath + "（追加模式下文件不存在，按新建处理；"
                    + ToolFs.splitLines(content).size() + " 行 / " + bytes + " 字节）" + chunkHint(bytes));
        }
        String existing = ToolFs.readText(file, MAX_BYTES);
        long totalBytes = existing.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + bytes;
        if (totalBytes > MAX_BYTES) {
            return ToolResult.error("追加后文件将达到 " + totalBytes + " 字节，超过 " + MAX_BYTES + " 字节上限: " + rel);
        }
        ToolFs.writeTextAtomic(file, existing + content);
        String shortPath = ToolFs.displayPath(ctx.root(), file);
        return ToolResult.ok("已追加到 " + shortPath + "（本次 " + bytes + " 字节，文件现有 "
                + ToolFs.splitLines(existing + content).size() + " 行 / " + totalBytes + " 字节）" + chunkHint(bytes));
    }

    /**
     * 单次内容偏大时的分段建议。
     *
     * <p>把「怎么写才不炸」直接放进工具结果里，比写死在系统提示更可靠：模型每次调用都能看到，
     * 且正好在它刚产生大内容、最可能继续灌更多的时候提示它改用 append。
     */
    private String chunkHint(int bytes) {
        if (bytes < CHUNK_HINT_BYTES) {
            return "";
        }
        return "\n提示：本次写入约 " + bytes / 1024 + "KB，已接近单次调用的安全体积。若还有后续内容，" + "请用 append=true 分段追加，不要在一次调用里继续增大 content。";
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
            String content = contentNode.asText();
            boolean append = args.get("append") != null && args.get("append").asBoolean(false);
            if (append) {
                // 追加 = 把新内容接在原文之后，用 diff 展示便于用户确认接续位置是否合理
                String head = rel + "（追加到文件末尾）";
                return head + "\n" + ToolFs.previewDiff(oldText, oldText + content, rel, 3, PREVIEW_MAX_LINES);
            }
            String head = rel + (Files.isRegularFile(file) ? "（覆盖已有文件）" : "（新建文件）");
            return head + "\n" + ToolFs.previewDiff(oldText, content, rel, 3, PREVIEW_MAX_LINES);
        } catch (Exception e) {
            return null;
        }
    }
}
