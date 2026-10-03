package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 只读工具：查看工作区 git 仓库的当前状态（等价于 {@code git status --short --branch}）。
 *
 * <p>相比让模型自己跑 {@code run_command}，本工具把命令固定为只读形式，并把输出限制在可读范围，
 * 既省 token 也避免模型顺手执行写操作。
 */
@Component
public class GitStatusTool implements Tool {

    private final HarnessProperties harnessProperties;

    public GitStatusTool(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return "git_status";
    }

    @Override
    public String description() {
        return "查看当前工作区 git 仓库的状态：当前分支、已暂存/未暂存/未跟踪的文件（等价 git status --short --branch）。"
                + "需要了解「我改动了哪些文件」时使用；查看具体改动内容请用 git_diff。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_READ;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        GitCommandSupport.Output out =
                GitCommandSupport.run(ctx, harnessProperties, "status", List.of("--short", "--branch"));
        if (!out.ok()) {
            return ToolResult.error(out.text());
        }
        String text = out.text().isBlank() ? "工作区干净，没有未提交的改动。" : out.text();
        return ToolResult.ok("git status：\n" + text);
    }
}
