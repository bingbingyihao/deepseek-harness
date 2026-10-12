package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link UnitTestTool} 与 {@link FunctionalTestTool} 的共享实现：参数解析 + 命令解析 + 输出渲染。
 *
 * <p>两个工具只在「默认命令怎么来」上不同（单元测试=项目固定命令；功能测试=用户给的验证清单），
 * 其余（执行、超时、汇总、安全边界）完全一致，故抽到此处避免两份实现走偏。
 */
final class TestTools {

    private TestTools() {}

    /**
     * 执行测试并渲染工具输出。
     *
     * @param kind {@code unit} / {@code functional}
     */
    static ToolResult runTests(
            ToolContext ctx, JsonNode args, HarnessProperties properties, String kind, String toolName) {
        if (ctx.root() == null) {
            return ToolResult.error("当前会话未绑定工作区目录，无法执行测试");
        }

        List<String> commands = parseCommands(args);
        if (commands.size() > TestCommandSupport.MAX_COMMANDS) {
            return ToolResult.error(
                    "一次最多执行 " + TestCommandSupport.MAX_COMMANDS + " 条命令（当前 " + commands.size() + " 条），请分批调用");
        }

        // 执行目录：可选子目录（仍受工作区边界约束）
        Path root = ctx.root();
        String rel = text(args, "path");
        if (rel != null && !rel.isBlank()) {
            try {
                root = ctx.resolve(rel.trim());
            } catch (IllegalArgumentException | IllegalStateException e) {
                return ToolResult.error(e.getMessage());
            }
            if (!Files.isDirectory(root)) {
                return ToolResult.error("目录不存在: " + rel);
            }
        }
        ToolContext runCtx = new ToolContext(root, ctx.sessionId(), ctx.cancelToken());

        int timeout = TestCommandSupport.DEFAULT_TIMEOUT_SEC;
        JsonNode timeoutNode = args == null ? null : args.get("timeout_seconds");
        if (timeoutNode != null && timeoutNode.isNumber()) {
            timeout = Math.min(Math.max(timeoutNode.asInt(), 1), TestCommandSupport.MAX_TIMEOUT_SEC);
        }

        StringBuilder header = new StringBuilder();
        if (commands.isEmpty()) {
            TestCommandSupport.Detected detected = TestCommandSupport.detect(root, kind);
            if (detected.command() == null) {
                return ToolResult.error("未能确定测试命令：" + detected.note());
            }
            commands.add(detected.command());
            header.append("已识别项目类型：")
                    .append(detected.stack())
                    .append("，自动使用命令：")
                    .append(detected.command())
                    .append("\n");
            if (detected.note() != null && !detected.note().isBlank()) {
                header.append("说明：").append(detected.note()).append("\n");
            }
            header.append("\n");
        } else {
            header.append("按指定命令执行（").append(commands.size()).append(" 条）：\n");
            for (String command : commands) {
                header.append("- ").append(command).append("\n");
            }
            header.append("\n");
        }
        if (rel != null && !rel.isBlank()) {
            header.append("执行目录：").append(rel).append("\n\n");
        }

        List<TestCommandSupport.CommandResult> results =
                TestCommandSupport.runAll(commands, runCtx, properties, timeout);

        StringBuilder sb = new StringBuilder("【")
                .append("unit".equals(kind) ? "单元测试" : "功能测试")
                .append("】\n\n")
                .append(header)
                .append(TestCommandSupport.summarize(results));

        long failedCount = results.stream().filter(r -> !r.ok()).count();
        if (failedCount == 0) {
            sb.append("所有命令均通过。\n");
        } else {
            sb.append("有 ").append(failedCount).append(" 条命令失败/超时：请定位到具体用例与断言差异，");
            sb.append("判断是「本次改动引入的回归」还是「用例本身需要更新」，并给出修复方案；");
            sb.append("如属于环境问题（依赖未安装、端口占用），请明确说明而不是当成代码缺陷。\n");
        }
        if ("functional".equals(kind)) {
            sb.append("提醒：功能测试会真实改动数据/环境，若发现有副作用，请确认是否使用了测试数据与测试环境。\n");
        }
        return new ToolResult(failedCount == 0, sb.toString());
    }

    /** 解析命令参数：支持 commands（数组）与 command（单条）两种写法。 */
    private static List<String> parseCommands(JsonNode args) {
        List<String> commands = new ArrayList<>();
        JsonNode array = args == null ? null : args.get("commands");
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                if (item != null && !item.isNull()) {
                    String command = item.asText("").trim();
                    if (!command.isEmpty()) {
                        commands.add(command);
                    }
                }
            }
        }
        if (commands.isEmpty()) {
            String single = text(args, "command");
            if (single != null && !single.isBlank()) {
                // 允许用换行分隔多条命令，便于模型一次写出整个验证清单
                for (String line : single.split("\\R")) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        commands.add(trimmed);
                    }
                }
            }
        }
        return commands;
    }

    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
