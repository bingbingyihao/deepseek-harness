package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 写操作工具：停止由 run_command(background=true) 启动的后台进程（连同其子进程树）。 */
@Component
public class ProcessStopTool implements Tool {

    private final BackgroundProcessManager processManager;

    public ProcessStopTool(BackgroundProcessManager processManager) {
        this.processManager = processManager;
    }

    @Override
    public String name() {
        return "process_stop";
    }

    @Override
    public String description() {
        return "停止由 run_command(background=true) 启动的后台进程（需传入其 pid），会连同子进程一并终止"
                + "（Windows 使用 taskkill /T /F），避免残留进程继续占用端口。";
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
                Map.of("pid", Map.of("type", "integer", "description", "要停止的后台进程号")),
                "required",
                java.util.List.of("pid"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        if (ctx.root() == null) {
            return ToolResult.error("当前会话未绑定工作区目录，无法停止后台进程");
        }
        JsonNode pidNode = args == null ? null : args.get("pid");
        if (pidNode == null || pidNode.isNull() || !pidNode.isNumber()) {
            return ToolResult.error("缺少参数: pid");
        }
        BackgroundProcessManager.Entry entry = processManager.find(pidNode.asLong(), ctx.root());
        if (entry == null) {
            return ToolResult.error("当前工作区不存在后台进程 pid=" + pidNode.asLong());
        }
        processManager.stop(entry);
        return ToolResult.ok(
                "已停止后台进程 pid=" + entry.pid() + "（命令: " + entry.command() + "）\n可调用 process_status 查看该工作区是否还有其他后台进程。");
    }
}
