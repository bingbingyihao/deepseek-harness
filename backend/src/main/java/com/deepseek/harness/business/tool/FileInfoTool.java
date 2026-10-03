package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 只读工具：查看工作区内单个路径的元信息（stat）。
 *
 * <p>用途：模型在决定「这个文件值不值得读」前先看大小/行数/是否二进制，能省下大量上下文 token。
 * 对文本文件额外给出总行数与换行符风格，便于配合 {@code read_file(offset/limit)} 与 {@code edit_lines}。
 */
@Component
public class FileInfoTool implements Tool {

    /** 统计行数时的最大文件大小：超过则不统计（避免为一个大文件白读一遍）。 */
    private static final long MAX_COUNT_BYTES = 4L * 1024 * 1024;

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    @Override
    public String name() {
        return "file_info";
    }

    @Override
    public String description() {
        return "查看工作区内某个文件/目录的元信息：类型、大小、修改时间、是否符号链接、是否为文本文件；" + "文本文件还会给出总行数与换行符风格（CRLF/LF）。在决定是否读取某文件前用它先确认体量。";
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
                Map.of("path", Map.of("type", "string", "description", "相对工作区根目录的文件或目录路径")),
                "required",
                List.of("path"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        try {
            Path target = ctx.resolve(rel);
            String display = rel.isBlank() ? "." : ToolFs.displayPath(ctx.root(), target);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return ToolResult.error("路径不存在: " + display);
            }
            StringBuilder sb = new StringBuilder("路径: " + display + "\n");
            boolean symlink = Files.isSymbolicLink(target);
            sb.append("类型: ")
                    .append(symlink ? "符号链接" : Files.isDirectory(target) ? "目录" : "文件")
                    .append('\n');
            if (symlink) {
                try {
                    sb.append("指向: ").append(Files.readSymbolicLink(target)).append('\n');
                } catch (IOException ignored) {
                    // 链接目标不可读时忽略
                }
            }
            sb.append("大小: ").append(Files.size(target)).append(" 字节\n");
            FileTime mtime = Files.getLastModifiedTime(target);
            sb.append("修改时间: ").append(TIME_FORMAT.format(mtime.toInstant())).append('\n');
            sb.append("可读: ").append(Files.isReadable(target) ? "是" : "否").append('\n');
            sb.append("可写: ").append(Files.isWritable(target) ? "是" : "否").append('\n');

            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                if (ToolFs.isProbablyText(target)) {
                    long size = Files.size(target);
                    if (size <= MAX_COUNT_BYTES) {
                        String content = ToolFs.readText(target, MAX_COUNT_BYTES);
                        sb.append("文本: 是，共 ")
                                .append(ToolFs.splitLines(content).size())
                                .append(" 行，换行符 ")
                                .append(describeEol(ToolFs.dominantEol(content)))
                                .append('\n');
                    } else {
                        sb.append("文本: 是（文件较大，未统计行数）\n");
                    }
                } else {
                    sb.append("文本: 否（按扩展名判断为二进制，read_file 会拒绝）\n");
                }
            } else if (Files.isDirectory(target)) {
                try (var stream = Files.list(target)) {
                    sb.append("直接子项: ").append(stream.count()).append(" 个\n");
                }
            }
            return ToolResult.ok(sb.toString());
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    private static String describeEol(String eol) {
        return switch (eol) {
            case "\r\n" -> "CRLF";
            case "\r" -> "CR";
            default -> "LF";
        };
    }
}
