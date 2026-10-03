package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * 只读工具：按文件名通配符（glob）查找文件，按修改时间倒序返回。
 *
 * <p>与 {@link SearchFilesTool} 互补：本工具按「名字形状」找（如 {@code **&#47;*.java}），
 * 后者按「内容/文件名关键字」找。自动跳过 .git/node_modules/target 等噪音目录。
 */
@Component
public class GlobFilesTool implements Tool {

    private static final int MAX_RESULTS = 200;

    private static final int MAX_SCAN = 20_000;

    @Override
    public String name() {
        return "glob_files";
    }

    @Override
    public String description() {
        return "按文件名通配符查找工作区内文件（如 **/*.java、src/**/*.test.js），按修改时间从新到旧返回。"
                + "支持 *（不跨目录）与 **（跨目录）、?（单字符）与 {a,b}（多选）。"
                + "想按文件内容查找请用 search_files。自动跳过 .git/node_modules/target 等目录。";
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
                        Map.entry("pattern", Map.of("type", "string", "description", "文件名通配符，如 **/*.java")),
                        Map.entry("path", Map.of("type", "string", "description", "限定搜索的子目录相对路径，缺省为整个工作区")),
                        Map.entry("max_results", Map.of("type", "integer", "description", "最多返回条数，默认 " + MAX_RESULTS)),
                        Map.entry("include_dirs", Map.of("type", "boolean", "description", "是否也返回匹配的目录，默认 false"))),
                "required",
                List.of("pattern"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String pattern = requireText(args, "pattern");
        if (pattern.isBlank()) {
            return ToolResult.error("pattern 不能为空");
        }
        String rel =
                args != null && args.get("path") != null && !args.get("path").isNull()
                        ? args.get("path").asText("")
                        : "";
        int maxResults = args != null
                        && args.get("max_results") != null
                        && args.get("max_results").isNumber()
                ? Math.max(args.get("max_results").asInt(), 1)
                : MAX_RESULTS;
        boolean includeDirs = args != null
                && args.get("include_dirs") != null
                && args.get("include_dirs").asBoolean(false);
        Pattern matcher = Pattern.compile(globToRegex(pattern.trim()));
        try {
            Path base = ctx.resolve(rel);
            if (!Files.isDirectory(base)) {
                return ToolResult.error("目录不存在: " + rel);
            }
            List<Path> hits = new ArrayList<>();
            int scanned = 0;
            boolean truncated = false;
            try (Stream<Path> stream = Files.walk(base, FileVisitOption.FOLLOW_LINKS)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    if (scanned++ >= MAX_SCAN) {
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
                    boolean isDir = Files.isDirectory(p);
                    if (isDir && !includeDirs) {
                        continue;
                    }
                    if (!isDir && !Files.isRegularFile(p)) {
                        continue;
                    }
                    String slashPath = relPath.toString().replace('\\', '/');
                    if (matcher.matcher(slashPath).matches()
                            || matcher.matcher(p.getFileName().toString()).matches()) {
                        hits.add(p);
                    }
                    if (hits.size() >= maxResults * 4) {
                        break; // 已收集足够候选，提前停止遍历（排序后再截断）
                    }
                }
            }
            if (hits.isEmpty()) {
                return ToolResult.ok("没有匹配「" + pattern + "」的文件");
            }
            hits.sort(Comparator.comparing((Path p) -> lastModified(p)).reversed());
            StringBuilder sb = new StringBuilder("匹配「" + pattern + "」的文件（按修改时间从新到旧）：\n");
            int shown = Math.min(hits.size(), maxResults);
            for (int i = 0; i < shown; i++) {
                Path p = hits.get(i);
                Path relPath = base.relativize(p);
                String slashPath = relPath.toString().replace('\\', '/');
                sb.append(Files.isDirectory(p) ? "[dir]  " : "       ")
                        .append(slashPath)
                        .append(Files.isDirectory(p) ? "/" : "")
                        .append("  （")
                        .append(formatTime(lastModified(p)))
                        .append('）')
                        .append('\n');
            }
            if (hits.size() > shown) {
                sb.append("…（共命中 ")
                        .append(hits.size())
                        .append(" 项，仅显示前 ")
                        .append(shown)
                        .append(" 项）\n");
            }
            if (truncated) {
                sb.append("…（扫描条目过多，已提前停止）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    private static boolean underNoiseDir(Path base, Path relPath) {
        for (Path part : relPath) {
            if (ToolFs.isNoiseDir(base.resolve(part))) {
                return true;
            }
        }
        return false;
    }

    private static FileTime lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    private static String formatTime(FileTime time) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(java.time.ZoneId.systemDefault())
                .format(time.toInstant());
    }

    /**
     * glob → 正则：{@code **} 跨目录、{@code *} 不跨目录、{@code ?} 单字符、{@code {a,b}} 多选。
     *
     * <p>为了让 {@code **&#47;*.java} 与 {@code src/**&#47;*.java} 都能匹配到根级/任意深度文件，
     * {@code **&#47;} 会被展开为「零层或多层目录」。
     */
    static String globToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        int i = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c == '*') {
                boolean doubleStar = i + 1 < glob.length() && glob.charAt(i + 1) == '*';
                if (doubleStar) {
                    i += 2;
                    // "**/" → 零层或多层目录
                    if (i < glob.length() && (glob.charAt(i) == '/' || glob.charAt(i) == '\\')) {
                        sb.append("(?:.*[/\\\\])?");
                        i++;
                    } else {
                        sb.append(".*");
                    }
                    continue;
                }
                sb.append("[^/\\\\]*");
                i++;
            } else if (c == '?') {
                sb.append("[^/\\\\]");
                i++;
            } else if (c == '{') {
                int end = glob.indexOf('}', i);
                if (end > i) {
                    String[] options = glob.substring(i + 1, end).split(",");
                    sb.append("(?:");
                    for (int k = 0; k < options.length; k++) {
                        if (k > 0) {
                            sb.append('|');
                        }
                        sb.append(Pattern.quote(options[k]));
                    }
                    sb.append(')');
                    i = end + 1;
                } else {
                    sb.append(Pattern.quote(String.valueOf(c)));
                    i++;
                }
            } else if (c == '/' || c == '\\') {
                sb.append("[/\\\\]");
                i++;
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
                i++;
            }
        }
        return sb.append('$').toString();
    }
}
