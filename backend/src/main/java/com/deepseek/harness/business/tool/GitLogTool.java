package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 只读工具：查看工作区 git 提交历史（{@code git log}）。
 *
 * <p>固定使用 {@code --no-color --date=short} 与紧凑格式，并限制条数，避免历史很长时输出失控。
 * 需要单个提交的完整改动时，可用 {@code path} 限定文件，或配合 git_diff 的 base 参数对比版本。
 */
@Component
public class GitLogTool implements Tool {

    private static final int DEFAULT_LIMIT = 20;

    private static final int MAX_LIMIT = 100;

    private final HarnessProperties harnessProperties;

    public GitLogTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return "git_log";
    }

    @Override
    public String description() {
        return "查看工作区 git 提交历史（git log）。默认最近 " + DEFAULT_LIMIT + " 条，可用 limit（上限 " + MAX_LIMIT
                + "）与 path 限定文件/目录。在需要了解「这个文件最近怎么改的」时使用。";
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
                        "limit",
                                Map.of(
                                        "type",
                                        "integer",
                                        "description",
                                        "返回条数，默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT),
                        "path", Map.of("type", "string", "description", "限定到某个文件/目录（相对工作区根目录）")),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        int limit =
                args != null && args.get("limit") != null && args.get("limit").isNumber()
                        ? args.get("limit").asInt()
                        : DEFAULT_LIMIT;
        limit = Math.min(Math.max(limit, 1), MAX_LIMIT);
        String path =
                args != null && args.get("path") != null && !args.get("path").isNull()
                        ? args.get("path").asText()
                        : null;

        List<String> gitArgs = new ArrayList<>();
        gitArgs.add("-n");
        gitArgs.add(String.valueOf(limit));
        gitArgs.add("--date=short");
        gitArgs.add("--pretty=format:%h  %ad  %an  %s");
        gitArgs.add("--no-color");
        if (path != null && !path.isBlank()) {
            try {
                gitArgs.add("--");
                gitArgs.add(ToolFs.displayPath(ctx.root(), ctx.resolve(path.trim())));
            } catch (IllegalArgumentException | IllegalStateException e) {
                return ToolResult.error(e.getMessage());
            }
        }

        GitCommandSupport.Output out = GitCommandSupport.run(ctx, harnessProperties, "log", gitArgs);
        if (!out.ok()) {
            return ToolResult.error(out.text());
        }
        if (out.text().isBlank()) {
            return ToolResult.ok("没有提交记录（可能是新仓库，尚无 commit）。");
        }
        return ToolResult.ok("最近 " + limit + " 条提交（hash / 日期 / 作者 / 说明）：\n" + out.text());
    }
}
