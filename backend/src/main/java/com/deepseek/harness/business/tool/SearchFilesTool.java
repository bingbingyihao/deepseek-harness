package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** 只读工具：在工作区内按关键字搜索文件名或文本内容。 */
@Component
public class SearchFilesTool implements Tool {

    private static final int MAX_FILES_SCAN = 4000;
    private static final long MAX_READ = 256L * 1024;
    private static final int MAX_RESULTS = 30;

    @Override
    public String name() {
        return "search_files";
    }

    @Override
    public String description() {
        return "在工作区内搜索关键字：匹配文件名或文本内容（大小写不敏感），返回命中的相对路径列表。" + "在需要定位代码/配置出现位置时使用。";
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
                        "keyword",
                        Map.of("type", "string", "description", "搜索关键字（文件名或内容）"),
                        "path",
                        Map.of("type", "string", "description", "限定搜索的子目录相对路径，缺省为整个工作区")),
                "required",
                java.util.List.of("keyword"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String keyword = requireText(args, "keyword").toLowerCase(Locale.ROOT);
        if (keyword.isBlank()) {
            return ToolResult.error("keyword 不能为空");
        }
        String rel = args != null && args.get("path") != null ? args.get("path").asText("") : "";
        try {
            Path base = ctx.resolve(rel);
            if (!Files.isDirectory(base)) {
                return ToolResult.error("目录不存在: " + rel);
            }
            StringBuilder sb = new StringBuilder();
            int results = 0;
            int scanned = 0;
            try (Stream<Path> stream = Files.walk(base)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    if (scanned++ >= MAX_FILES_SCAN) {
                        sb.append("…（扫描文件过多，已停止）\n");
                        break;
                    }
                    if (p.equals(base)) continue;
                    Path relPath = base.relativize(p);
                    boolean underNoise = false;
                    for (Path part : relPath) {
                        if (ToolFs.isNoiseDir(base.resolve(part))) {
                            underNoise = true;
                            break;
                        }
                    }
                    if (underNoise) continue;
                    if (!Files.isRegularFile(p)) continue;

                    boolean hit =
                            p.getFileName().toString().toLowerCase(Locale.ROOT).contains(keyword);
                    if (!hit && ToolFs.isProbablyText(p) && Files.size(p) <= MAX_READ) {
                        try {
                            String text = Files.readString(p, StandardCharsets.UTF_8);
                            hit = text.toLowerCase(Locale.ROOT).contains(keyword);
                        } catch (IOException ignored) {
                            // 读取失败按未命中处理
                        }
                    }
                    if (hit) {
                        sb.append("- ")
                                .append(relPath.toString().replace('\\', '/'))
                                .append('\n');
                        if (++results >= MAX_RESULTS) {
                            sb.append("…（命中过多，仅显示前 ").append(MAX_RESULTS).append(" 条）\n");
                            break;
                        }
                    }
                }
            }
            if (results == 0) {
                return ToolResult.ok("未找到包含「" + keyword + "」的文件");
            }
            return ToolResult.ok("匹配「" + keyword + "」的文件：\n" + sb);
        } catch (IllegalStateException | IOException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
