package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 只读工具：提交前检查（git commit check）。
 *
 * <p>把「提交前该看的几件事」固化成一次调用，避免模型自己拼命令、也避免漏项：
 * 仓库状态与分支、暂存内容概览、改动规模、冲突标记残留、遗留调试代码、疑似密钥进入改动。
 *
 * <p>为什么只做检查、不做提交：{@code git commit}/{@code push} 属于会改变仓库与远端状态的操作，
 * 应由用户明确决定。本工具刻意只使用 {@link GitCommandSupport} 的只读子命令白名单，
 * 结论以「建议」形式给出，模型不得据此直接提交。
 */
@Component
public class GitCommitCheckTool implements Tool {

    public static final String NAME = "git_commit_check";

    /** diff 分析窗口：比默认只读工具更大，尽量覆盖一次完整改动的 diff。 */
    private static final int MAX_DIFF_CHARS = 120_000;

    /** 单条提示附带的证据行数上限。 */
    private static final int MAX_EVIDENCE = 8;

    /** 冲突标记（未解决冲突会直接写进文件）。 */
    private static final Pattern CONFLICT_MARKER = Pattern.compile("^(<{7}|={7}|>{7})(\\s|$).*$", Pattern.MULTILINE);

    /** 遗留调试代码：新增行里的打印/断点（按语言分别匹配，避免把正常日志误报）。 */
    private static final List<Pattern> DEBUG_PATTERNS = List.of(
            Pattern.compile("\\bSystem\\.out\\.print"),
            Pattern.compile("(?<![\\w.])print\\s*\\("),
            Pattern.compile("console\\.log\\s*\\("),
            Pattern.compile("(?<![\\w.])debugger\\s*;"),
            Pattern.compile("\\bvar_dump\\s*\\("),
            Pattern.compile("\\bdd\\s*\\(\\s*\\$"));

    /** 疑似密钥：只看「新增行」，命中即视为必须人工确认的高危项。 */
    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile("\\b(AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{20,})\\b"),
            Pattern.compile(
                    "(?i)\\b(password|passwd|secret|api[_-]?key|access[_-]?key|auth[_-]?token|private[_-]?key)\\b"
                            + "\\s*[:=]\\s*[\"']?(?![\\s\"'<${*\\[]|xxx|your|change|example|placeholder)"
                            + "[A-Za-z0-9_\\-+/=.]{8,}"));

    /** 大文件/大改动阈值：超过即提示「确认不是误提交的产物」。 */
    private static final int LARGE_DIFF_LINES = 800;

    private final HarnessProperties harnessProperties;

    public GitCommitCheckTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "提交前检查：汇总当前 git 状态（分支/暂存/未跟踪）、本次改动规模，并检查改动中的冲突标记残留、"
                + "遗留调试代码（print/console.log/debugger）与疑似硬编码密钥，给出「可以提交 / 不建议提交」的结论与建议的提交信息。"
                + "用户说「提交前检查/检查这次的改动」时，或你准备汇报「改动完成」且本次涉及多个文件时可自行触发。"
                + "本工具只做只读检查，不会执行 git commit / push——提交请由用户确认后执行。";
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
                        Map.entry("path", Map.of("type", "string", "description", "限定检查某个文件/目录的改动（相对工作区根目录）")),
                        Map.entry(
                                "staged", Map.of("type", "boolean", "description", "是否只检查已暂存的改动（默认 false=检查工作区全部改动）"))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        boolean staged = flag(args, "staged", false);
        String rel = text(args, "path");

        List<String> pathArgs = new ArrayList<>();
        if (rel != null && !rel.isBlank()) {
            try {
                pathArgs.add("--");
                pathArgs.add(ToolFs.displayPath(ctx.root(), ctx.resolve(rel.trim())));
            } catch (IllegalArgumentException | IllegalStateException e) {
                return ToolResult.error(e.getMessage());
            }
        }

        // 1) 仓库状态（分支 + 待提交文件）
        GitCommandSupport.Output status = GitCommandSupport.run(
                ctx, harnessProperties, "status", List.of("--short", "--branch", "--untracked-files=all"));
        if (!status.ok()) {
            return ToolResult.error(status.text());
        }

        // 2) 改动统计与完整 diff（staged 时看 --cached）
        List<String> statArgs = new ArrayList<>();
        List<String> diffArgs = new ArrayList<>();
        if (staged) {
            statArgs.add("--cached");
            diffArgs.add("--cached");
        }
        statArgs.add("--stat");
        statArgs.addAll(pathArgs);
        diffArgs.add("--no-color");
        diffArgs.add("--unified=0");
        diffArgs.addAll(pathArgs);

        GitCommandSupport.Output stat = GitCommandSupport.run(ctx, harnessProperties, "diff", statArgs);
        GitCommandSupport.Output diff = GitCommandSupport.run(ctx, harnessProperties, "diff", diffArgs, MAX_DIFF_CHARS);
        if (!stat.ok()) {
            return ToolResult.error(stat.text());
        }
        if (!diff.ok()) {
            return ToolResult.error(diff.text());
        }

        return ToolResult.ok(render(ctx, status.text(), stat.text(), diff.text(), staged, rel));
    }

    /** 组装报告：状态 → 改动规模 → 逐项检查 → 结论。 */
    private String render(
            ToolContext ctx, String statusText, String statText, String diffText, boolean staged, String rel) {
        String scope = rel == null || rel.isBlank() ? "全部改动" : rel + " 的改动";
        StringBuilder sb = new StringBuilder("提交前检查（" + (staged ? "已暂存内容" : scope) + "）\n\n");

        sb.append("## 仓库状态\n");
        sb.append(statusText.isBlank() ? "（无法读取仓库状态）\n" : statusText + "\n");

        int changedFiles = countChangedFiles(statText);
        List<String> added = addedLines(diffText);
        boolean diffTruncated = diffText.contains("…（输出过长，已截断）");

        sb.append("\n## 改动规模\n");
        if (statText.isBlank()) {
            sb.append("没有 diff（可能改动都已提交，或路径限定后无改动）。\n");
        } else {
            sb.append("变更 ")
                    .append(changedFiles)
                    .append(" 个文件，新增/修改行 ")
                    .append(added.size())
                    .append(" 行");
            if (diffTruncated) {
                sb.append("（diff 过大已截断，以下检查基于可见部分）");
            }
            sb.append("\n\n```\n").append(statText.stripTrailing()).append("\n```\n");
        }

        // 冲突标记：在「新增行」里找（diff 行自带 +/- 前缀，不能直接对 diff 原文做行首匹配）
        List<String> conflicts = new ArrayList<>();
        // 调试代码 / 密钥：同样只看新增行
        List<String> debugHits = new ArrayList<>();
        List<String> secretHits = new ArrayList<>();
        for (String line : added) {
            if (CONFLICT_MARKER.matcher(line.trim()).find()) {
                conflicts.add(line.trim());
            }
            for (Pattern pattern : DEBUG_PATTERNS) {
                if (pattern.matcher(line).find()) {
                    debugHits.add(line.trim());
                    break;
                }
            }
            for (Pattern pattern : SECRET_PATTERNS) {
                if (pattern.matcher(line).find()) {
                    secretHits.add(mask(line.trim()));
                    break;
                }
            }
        }
        sb.append("\n## 逐项检查\n");
        List<String> blockers = new ArrayList<>();
        appendCheck(sb, "冲突标记残留", conflicts, "必须解决冲突并删除标记后再提交", true, blockers);
        appendCheck(sb, "疑似硬编码密钥", secretHits, "确认是否为真实凭据：是则改为环境变量注入并轮换该密钥，绝不提交", true, blockers);
        appendCheck(sb, "遗留调试代码", debugHits, "确认是否要保留：临时调试语句建议删除", false, blockers);

        boolean largeDiff = added.size() > LARGE_DIFF_LINES;
        sb.append("- 改动规模：")
                .append(largeDiff ? "偏大（" + added.size() + " 行新增/修改）" : "正常（" + added.size() + " 行新增/修改）")
                .append(largeDiff ? "，建议确认没有误提交的构建产物/大文件\n" : "\n");

        boolean clean = isClean(statusText);
        sb.append("\n## 结论\n");
        if (clean) {
            sb.append("没有待提交的改动，无需提交。\n");
        } else if (!blockers.isEmpty()) {
            sb.append("**不建议现在提交**：存在 ").append(String.join("、", blockers)).append("，请先处理上述问题。\n");
        } else if (statText.isBlank()) {
            sb.append("暂无可比较的改动内容（可能都已暂存到其它状态），请确认是否指定了错误的路径或 staged 参数。\n");
        } else {
            sb.append("**可以提交**：未发现阻塞项。\n");
        }

        sb.append("\n## 建议的提交信息\n");
        sb.append(proposeCommitMessage(changedFiles, added.size(), clean, statText, changedFileList(statText)));
        sb.append("\n提醒：提交与推送由用户决定。请把上面的检查结果与建议的提交信息汇报给用户，" + "由用户确认后再执行（不要自行 git commit / git push）。\n");
        return sb.toString();
    }

    /** 追加一项检查结果；命中且 severe=true 时记为阻塞项。 */
    private void appendCheck(
            StringBuilder sb,
            String title,
            List<String> hits,
            String suggestion,
            boolean severe,
            List<String> blockers) {
        if (hits.isEmpty()) {
            sb.append("- ").append(title).append("：未发现\n");
            return;
        }
        sb.append("- ").append(title).append("：发现 ").append(hits.size()).append(" 处\n");
        for (int i = 0; i < Math.min(hits.size(), MAX_EVIDENCE); i++) {
            sb.append("    · ").append(hits.get(i)).append("\n");
        }
        if (hits.size() > MAX_EVIDENCE) {
            sb.append("    · …（其余 ").append(hits.size() - MAX_EVIDENCE).append(" 处省略）\n");
        }
        sb.append("    建议：").append(suggestion).append("\n");
        if (severe) {
            blockers.add(title);
        }
    }

    /** 基于改动文件与规模给一条符合常见规范的提交信息建议（仅建议，不执行提交）。 */
    private String proposeCommitMessage(
            int changedFiles, int addedLines, boolean clean, String statText, List<String> files) {
        if (clean || statText.isBlank()) {
            return "（暂无改动，无需提交信息）\n";
        }
        String type = guessType(files);
        String scope = guessScope(files);
        String subject = "调整" + (scope.isEmpty() ? "" : scope + " ") + "相关实现";
        String header = type + (scope.isEmpty() ? "" : "(" + scope + ")") + ": " + subject;
        return "```\n" + header + "\n```\n（以上为自动建议："
                + "type 取 " + type + "（如为纯文档用 docs、纯格式化用 style）；"
                + "请结合本次实际改动改成准确的说明，正文可补充「为什么改」与验证方式）\n";
    }

    /** 依据改动文件路径猜提交类型（只影响建议文案，不参与任何自动提交）。 */
    private String guessType(List<String> files) {
        if (files.isEmpty()) {
            return "chore";
        }
        boolean allDocs = files.stream().allMatch(f -> f.endsWith(".md") || f.endsWith(".txt") || f.contains("docs/"));
        if (allDocs) {
            return "docs";
        }
        boolean allTests = files.stream().allMatch(f -> f.contains("test") || f.contains("spec"));
        if (allTests) {
            return "test";
        }
        boolean anySource =
                files.stream().anyMatch(f -> f.matches(".*\\.(java|kt|js|ts|tsx|jsx|vue|py|go|rs|cs|c|cpp|h)$"));
        return anySource ? "feat" : "chore";
    }

    /** 取改动文件的公共目录作为 scope 建议（顶层目录名）。 */
    private String guessScope(List<String> files) {
        for (String file : files) {
            int slash = file.indexOf('/');
            if (slash > 0) {
                return file.substring(0, slash);
            }
        }
        return "";
    }

    /**
     * 工作区是否干净。
     *
     * <p>注意 {@code git status --branch} 的输出<b>总是</b>包含 {@code ## 分支名} 这一行，
     * 因此不能用「输出是否为空」判断干净，必须排除该分支行后再判断。
     */
    private boolean isClean(String statusText) {
        if (statusText == null) {
            return false;
        }
        for (String line : statusText.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("##")) {
                continue;
            }
            return false;
        }
        return true;
    }

    /** 从 --stat 输出里解析变更文件数（最后一行形如「3 files changed, ...」）。 */
    private int countChangedFiles(String statText) {
        if (statText == null || statText.isBlank()) {
            return 0;
        }
        Matcher matcher = Pattern.compile("(\\d+)\\s+files?\\s+changed").matcher(statText);
        if (matcher.find()) {
            return Integer.parseInt(matcher.group(1));
        }
        return changedFileList(statText).size();
    }

    /** 从 --stat 输出里解析文件名列表。 */
    private List<String> changedFileList(String statText) {
        List<String> files = new ArrayList<>();
        if (statText == null) {
            return files;
        }
        for (String line : statText.split("\n")) {
            if (line.isBlank() || line.contains("files changed") || line.trim().startsWith("|")) {
                continue;
            }
            int bar = line.indexOf('|');
            if (bar > 0) {
                String name = line.substring(0, bar).trim();
                if (!name.isEmpty()) {
                    files.add(name);
                }
            }
        }
        return files;
    }

    /** 提取 diff 中的新增行（去掉开头的 '+'，排除 '+++' 文件头）。 */
    private List<String> addedLines(String diffText) {
        List<String> added = new ArrayList<>();
        if (diffText == null) {
            return added;
        }
        for (String line : diffText.split("\n")) {
            if (line.startsWith("+") && !line.startsWith("+++")) {
                added.add(line.substring(1));
            }
        }
        return added;
    }

    /** 输出疑似密钥时做了掩码（不回显完整值，避免把密钥再次写进对话与日志）。 */
    private String mask(String line) {
        String masked = line.replaceAll("([A-Za-z0-9_\\-+/=.]{4})[A-Za-z0-9_\\-+/=.]{6,}", "$1****");
        return masked.length() > 160 ? masked.substring(0, 160) + "…" : masked;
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
