package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 信息类工具：维护当前会话的任务清单（todo list）。
 *
 * <p>用途：让模型在多步任务中显式维护计划与进度，用户可在工具卡上直观看到「打算做几件事、做到哪了」。
 * 状态仅保存在内存中、按会话隔离，不落库（刷新页面后历史卡片仍保留最后一次内容，但清单本身不恢复）。
 *
 * <p>刻意做成 {@code CAP_INFO}（信息类）而非 {@code CAP_WRITE}：它不改动工作区任何文件，
 * 只读权限下也应允许使用；否则「只读模式」下模型连记录计划都做不到。
 */
@Component
public class TodoWriteTool implements Tool {

    private static final int MAX_ITEMS = 50;

    private static final int MAX_TEXT_CHARS = 200;

    private static final List<String> STATUSES = List.of("pending", "in_progress", "completed");

    /** 会话 id → 最近一次提交的清单（内存态，不落库）。 */
    private final Map<Long, List<Item>> bySession = new ConcurrentHashMap<>();

    /** 一条待办。 */
    private record Item(String content, String status) {}

    @Override
    public String name() {
        return "todo_write";
    }

    @Override
    public String description() {
        return "创建或更新当前会话的任务清单，用于多步任务中显式跟踪计划与进度（前端会展示为清单卡片）。"
                + "传入 items 数组，每项 {content, status}，status 取值 pending / in_progress / completed。"
                + "整份清单会覆盖上一次的内容，因此每次都要传完整列表。适合 3 步以上的复杂任务；简单任务无需使用。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_INFO;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "items",
                        Map.of(
                                "type",
                                "array",
                                "description",
                                "完整任务清单（覆盖式更新），最多 " + MAX_ITEMS + " 项",
                                "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "content", Map.of("type", "string", "description", "任务描述"),
                                                "status",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "description",
                                                                "pending（待办）/ in_progress（进行中）/ completed（已完成）")),
                                        "required",
                                        List.of("content", "status"),
                                        "additionalProperties",
                                        false))),
                "required",
                List.of("items"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        JsonNode itemsNode = args == null ? null : args.get("items");
        if (itemsNode == null || !itemsNode.isArray()) {
            return ToolResult.error("items 必须是数组，每项为 {content, status}");
        }
        if (itemsNode.size() > MAX_ITEMS) {
            return ToolResult.error("任务条数过多（" + itemsNode.size() + "），上限 " + MAX_ITEMS);
        }
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < itemsNode.size(); i++) {
            JsonNode node = itemsNode.get(i);
            if (node == null || !node.isObject()) {
                return ToolResult.error("items[" + i + "] 不是对象，应为 {content, status}");
            }
            String content = node.path("content").asText("").trim();
            if (content.isEmpty()) {
                return ToolResult.error("items[" + i + "].content 不能为空");
            }
            if (content.length() > MAX_TEXT_CHARS) {
                content = content.substring(0, MAX_TEXT_CHARS) + "…";
            }
            String status = node.path("status").asText("pending").trim();
            if (!STATUSES.contains(status)) {
                return ToolResult.error(
                        "items[" + i + "].status 不合法: " + status + "（可用 " + String.join(" / ", STATUSES) + "）");
            }
            items.add(new Item(content, status));
        }

        if (ctx.sessionId() != null) {
            bySession.put(ctx.sessionId(), items);
        }
        if (items.isEmpty()) {
            return ToolResult.ok("任务清单已清空。");
        }

        long done = items.stream().filter(it -> "completed".equals(it.status())).count();
        StringBuilder sb = new StringBuilder("任务清单已更新（" + done + "/" + items.size() + " 已完成）：\n");
        for (Item item : items) {
            sb.append(mark(item.status())).append(' ').append(item.content()).append('\n');
        }
        return ToolResult.ok(sb.toString());
    }

    private static String mark(String status) {
        return switch (status) {
            case "completed" -> "[x]";
            case "in_progress" -> "[~]";
            default -> "[ ]";
        };
    }
}
