package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 只读工具：查看由 run_command(background=true) 启动的后台进程的运行状态与最新日志。
 *
 * <p>能力类别为 {@code CAP_READ} 而非 {@code CAP_WRITE}：本工具只读取内存中的进程登记与输出缓冲，
 * 不改变任何状态。若把它归为写类，「只读」权限下连轮询日志都做不到——用户只能被迫把会话整体升到
 * {@code 自动（Ask）} 才能看一眼 dev server 有没有起来，反而扩大了写工具的暴露面。
 * 真正会改变状态的是 {@link ProcessStopTool}，它仍保持 {@code CAP_WRITE}。
 */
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
        return ToolRegistry.CAP_READ;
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
