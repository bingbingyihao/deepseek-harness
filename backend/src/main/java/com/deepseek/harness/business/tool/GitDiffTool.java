package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 只读工具：查看工作区 git 仓库的改动内容（{@code git diff}）。
 *
 * <p>支持三种范围：未暂存改动（默认）、已暂存改动（{@code staged=true}）、以及指定版本对比
 * （{@code base} + {@code path}）。为避免参数被用于注入写操作，{@code base} 只做浅校验，
 * 且始终以 {@code --} 分隔路径，子命令本身固定在只读白名单内。
 */
@Component
public class GitDiffTool implements Tool {

    /** 单次 diff 的最大行数（防止一次改动过大把上下文灌满）。 */
    private static final int MAX_LINES = 800;

    private final HarnessProperties harnessProperties;

    public GitDiffTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return "git_diff";
    }

    @Override
    public String description() {
        return "查看工作区 git 改动内容（git diff）。默认显示未暂存的改动；staged=true 显示已暂存改动；"
                + "也可用 base（如 HEAD~1、main）与 path 限定范围。输出超过 " + MAX_LINES
                + " 行会截断。在提交/确认改动前核对 diff 时使用。";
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
                        Map.entry(
                                "staged",
                                Map.of("type", "boolean", "description", "是否查看已暂存的改动（git diff --cached），默认 false")),
                        Map.entry("base", Map.of("type", "string", "description", "对比基准版本，如 HEAD~1、main；缺省为工作区改动")),
                        Map.entry("path", Map.of("type", "string", "description", "限定到某个文件/目录（相对工作区根目录）")),
                        Map.entry("stat_only", Map.of("type", "boolean", "description", "只看改动统计（--stat），默认 false"))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        boolean staged = flag(args, "staged", false);
        boolean statOnly = flag(args, "stat_only", false);
        String base = text(args, "base");
        String path = text(args, "path");

        List<String> gitArgs = new ArrayList<>();
        if (staged) {
            gitArgs.add("--cached");
        }
        if (statOnly) {
            gitArgs.add("--stat");
        }
        gitArgs.add("--no-color");
        gitArgs.add("--unified=3");
        if (base != null && !base.isBlank()) {
            if (!isSafeRef(base)) {
                return ToolResult.error("base 参数不合法（仅允许字母/数字/._-/^~@{}:）：" + base);
            }
            gitArgs.add(base.trim());
        }
        if (path != null && !path.isBlank()) {
            try {
                // 用 resolve 校验路径合法性（越界直接拒绝），再转为相对路径传给 git
                gitArgs.add("--");
                gitArgs.add(ToolFs.displayPath(ctx.root(), ctx.resolve(path.trim())));
            } catch (IllegalArgumentException | IllegalStateException e) {
                return ToolResult.error(e.getMessage());
            }
        }

        GitCommandSupport.Output out = GitCommandSupport.run(ctx, harnessProperties, "diff", gitArgs);
        if (!out.ok()) {
            return ToolResult.error(out.text());
        }
        if (out.text().isBlank()) {
            return ToolResult.ok(staged ? "没有已暂存的改动。" : "没有未暂存的改动。");
        }
        String text = out.text();
        String[] lines = text.split("\n", -1);
        if (lines.length > MAX_LINES) {
            text = String.join("\n", java.util.Arrays.copyOfRange(lines, 0, MAX_LINES)) + "\n…（diff 过长，仅显示前 "
                    + MAX_LINES + " 行，共 " + lines.length + " 行）";
        }
        return ToolResult.ok("git diff" + (staged ? "（已暂存）" : "") + "：\n" + text);
    }

    /** ref 名浅校验：只允许 git 引用常见字符，杜绝参数被当成额外选项（如 --output=...）。 */
    private static boolean isSafeRef(String ref) {
        String trimmed = ref.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("-")) {
            return false;
        }
        return trimmed.matches("[A-Za-z0-9._/^~@{}:\\-]+");
    }

    private static boolean flag(JsonNode args, String field, boolean defaultValue) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? defaultValue : node.asBoolean(defaultValue);
    }

    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
