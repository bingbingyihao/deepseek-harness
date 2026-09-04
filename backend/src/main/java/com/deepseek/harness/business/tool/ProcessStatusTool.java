package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 写操作工具：查看由 run_command(background=true) 启动的后台进程的运行状态与最新日志。 */
@Component
public class ProcessStatusTool implements Tool {

    private final BackgroundProcessManager processManager;

    public ProcessStatusTool(BackgroundProcessManager processManager) {
        this.processManager = processManager;
    }

    @Override
    public String name() {
        return "process_status";
    }

    @Override
    public String description() {
        return "查看由 run_command(background=true) 启动的后台进程：传入 pid 查看单个进程的运行状态/"
                + "退出码/启动时长/最新输出日志；不传 pid 则列出当前工作区全部后台进程。"
                + "后台运行 dev server 等常驻服务后，请用本工具轮询日志确认其启动成功、未报错退出。";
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
                Map.of(
                        "pid",
                        Map.of("type", "integer", "description", "后台进程号（run_command background=true 返回的 pid）；不传则列出全部")),
                "required",
                java.util.List.of(),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        if (ctx.root() == null) {
            return ToolResult.error("当前会话未绑定工作区目录，无法查看后台进程");
        }
        JsonNode pidNode = args == null ? null : args.get("pid");
        if (pidNode != null && !pidNode.isNull()) {
            if (!pidNode.isNumber()) {
                return ToolResult.error("pid 必须是整数");
            }
            BackgroundProcessManager.Entry entry = processManager.find(pidNode.asLong(), ctx.root());
            if (entry == null) {
                return ToolResult.error("当前工作区不存在后台进程 pid=" + pidNode.asLong());
            }
            return ToolResult.ok(processManager.describe(entry));
        }
        return ToolResult.ok(processManager.listText(ctx.root()));
    }
}
