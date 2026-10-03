package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** 只读工具：在工作区内按关键字搜索文件名或文本内容。 */
@Component
public class SearchFilesTool implements Tool {

    private static final int MAX_FILES_SCAN = 4000;
    private static final long MAX_READ = 256L * 1024;
    private static final int MAX_RESULTS = 30;

    /** 单个文件内最多报告的命中行数，避免超长匹配把输出撑爆。 */
    private static final int MAX_HITS_PER_FILE = 5;

    /** 单条输出行的最大字符数（长行截断）。 */
    private static final int MAX_LINE_CHARS = 240;

    @Override
    public String name() {
        return "search_files";
    }

    @Override
    public String description() {
        return "在工作区内搜索关键字（大小写不敏感；regex=true 时按正则匹配），默认同时匹配文件名与文本内容。"
                + "命中文本行时返回「路径:行号: 行内容」，并可用 context 附带前后各 N 行上下文；"
                + "可用 include/exclude 限定文件名（如 include=\"*.java\"）。在需要定位代码/配置出现位置时使用。";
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
                Map.ofEntries(
                        Map.entry("keyword", Map.of("type", "string", "description", "搜索关键字（文件名或内容）")),
                        Map.entry("path", Map.of("type", "string", "description", "限定搜索的子目录相对路径，缺省为整个工作区")),
                        Map.entry("regex", Map.of("type", "boolean", "description", "是否按正则表达式匹配，默认 false（子串匹配）")),
                        Map.entry("case_sensitive", Map.of("type", "boolean", "description", "是否区分大小写，默认 false")),
                        Map.entry("context", Map.of("type", "integer", "description", "命中行前后附带的上下文行数，默认 0")),
                        Map.entry(
                                "include",
                                Map.of("type", "string", "description", "仅搜索文件名匹配该通配符（* 与 ?，如 *.java）的文件，缺省不限制")),
                        Map.entry(
                                "exclude",
                                Map.of("type", "string", "description", "排除文件名匹配该通配符（* 与 ?，如 *.min.js）的文件，缺省不排除")),
                        Map.entry(
                                "max_results",
                                Map.of("type", "integer", "description", "最多返回的命中文件数，默认 " + MAX_RESULTS))),
                "required",
                java.util.List.of("keyword"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rawKeyword = requireText(args, "keyword");
        if (rawKeyword.isBlank()) {
            return ToolResult.error("keyword 不能为空");
        }
        boolean regex = flag(args, "regex", false);
        boolean caseSensitive = flag(args, "case_sensitive", false);
        int context = Math.max(intArg(args, "context", 0), 0);
        int maxResults = Math.max(intArg(args, "max_results", MAX_RESULTS), 1);
        String include = text(args, "include");
        String exclude = text(args, "exclude");
        String rel = text(args, "path");

        Pattern pattern;
        try {
            int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            // 非正则模式下按字面量匹配，避免用户关键字里的 . * 等被当作元字符
            pattern = Pattern.compile(regex ? rawKeyword : Pattern.quote(rawKeyword), flags);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("正则表达式不合法: " + e.getMessage());
        }

        try {
            Path base = ctx.resolve(rel);
            if (!Files.isDirectory(base)) {
                return ToolResult.error("目录不存在: " + rel);
            }
            StringBuilder sb = new StringBuilder();
            int fileHits = 0;
            int scanned = 0;
            boolean truncated = false;
            try (Stream<Path> stream = Files.walk(base)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    if (scanned++ >= MAX_FILES_SCAN) {
                        truncated = true;
                        break;
                    }
                    if (p.equals(base)) {
                        continue;
                    }
                    Path relPath = base.relativize(p);
                    if (underNoiseDir(base, relPath)) {
                        continue;
                    }
                    if (!Files.isRegularFile(p)) {
                        continue;
                    }
                    String name = p.getFileName().toString();
                    if (!matchGlob(name, include, true) || matchGlob(name, exclude, false)) {
                        continue;
                    }
                    String display = relPath.toString().replace('\\', '/');

                    // 1) 文件名命中
                    boolean nameHit = pattern.matcher(name).find();
                    // 2) 内容命中（文本文件且不超读取上限）
                    List<String> matchedLines = List.of();
                    List<String> allLines = List.of();
                    if (ToolFs.isProbablyText(p) && Files.size(p) <= MAX_READ) {
                        String text;
                        try {
                            text = Files.readString(p, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            text = null;
                        }
                        if (text != null) {
                            allLines = ToolFs.splitLines(text);
                            matchedLines = new ArrayList<>();
                            for (int i = 0; i < allLines.size(); i++) {
                                if (pattern.matcher(allLines.get(i)).find()) {
                                    matchedLines.add(allLines.get(i));
                                    if (matchedLines.size() >= MAX_HITS_PER_FILE) {
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    if (!nameHit && matchedLines.isEmpty()) {
                        continue;
                    }

                    if (fileHits > 0) {
                        sb.append('\n');
                    }
                    sb.append(display);
                    if (nameHit) {
                        sb.append("（文件名匹配）");
                    }
                    sb.append('\n');
                    appendLineHits(sb, allLines, pattern, context);

                    if (++fileHits >= maxResults) {
                        sb.append("…（命中过多，仅显示前 ").append(maxResults).append(" 个文件）\n");
                        break;
                    }
                }
            }
            if (fileHits == 0) {
                return ToolResult.ok("未找到匹配「" + rawKeyword + "」的文件或内容");
            }
            if (truncated) {
                sb.append("…（扫描文件过多，已停止）\n");
            }
            return ToolResult.ok("匹配「" + rawKeyword + "」的结果：\n\n" + sb);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    /** 追加文件内的命中行（含可选上下文），带 1-based 行号；无内容命中时输出「（仅文件名匹配）」。 */
    private void appendLineHits(StringBuilder sb, List<String> allLines, Pattern pattern, int context) {
        if (allLines.isEmpty()) {
            return;
        }
        List<int[]> ranges = new ArrayList<>();
        int hits = 0;
        for (int i = 0; i < allLines.size(); i++) {
            if (!pattern.matcher(allLines.get(i)).find()) {
                continue;
            }
            int from = Math.max(i - context, 0);
            int to = Math.min(i + context, allLines.size() - 1);
            if (!ranges.isEmpty() && from <= ranges.get(ranges.size() - 1)[1] + 1) {
                // 与上一段重叠/相邻：合并，避免同一行重复输出
                ranges.get(ranges.size() - 1)[1] = Math.max(ranges.get(ranges.size() - 1)[1], to);
            } else {
                ranges.add(new int[] {from, to});
            }
            if (++hits >= MAX_HITS_PER_FILE) {
                break;
            }
        }
        if (ranges.isEmpty()) {
            sb.append("（仅文件名匹配）\n");
            return;
        }
        boolean first = true;
        for (int[] range : ranges) {
            if (!first) {
                sb.append("  …\n");
            }
            first = false;
            for (int i = range[0]; i <= range[1]; i++) {
                String no = String.valueOf(i + 1);
                String line = allLines.get(i);
                if (line.length() > MAX_LINE_CHARS) {
                    line = line.substring(0, MAX_LINE_CHARS) + "…";
                }
                sb.append(String.format("%5s: %s%n", no, line));
            }
        }
    }

    /** 路径中任一目录段为噪音目录（.git/node_modules 等）时跳过。 */
    private boolean underNoiseDir(Path base, Path relPath) {
        for (Path part : relPath) {
            if (ToolFs.isNoiseDir(base.resolve(part))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 文件名通配符匹配（仅支持 {@code *} 与 {@code ?}，大小写不敏感）。
     *
     * @param blankResult 通配符为空时返回的值（include 空应为 true=不限制，exclude 空应为 false=不排除）
     */
    private static boolean matchGlob(String name, String glob, boolean blankResult) {
        if (glob == null || glob.isBlank()) {
            return blankResult;
        }
        String regex = globToRegex(glob.trim());
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(name).matches();
    }

    private static String globToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append('.');
                    // 其余字符一律按字面量处理
                default -> sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return sb.append('$').toString();
    }

    /** 读取可选布尔参数。 */
    private static boolean flag(JsonNode args, String field, boolean defaultValue) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? defaultValue : node.asBoolean(defaultValue);
    }

    /** 读取可选字符串参数（缺失返回 null）。 */
    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    /** 读取可选整型参数（缺失/非法时取默认值）。 */
    private static int intArg(JsonNode args, String field, int defaultValue) {
        JsonNode node = args == null ? null : args.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return node.isNumber() ? node.asInt() : defaultValue;
    }
}
