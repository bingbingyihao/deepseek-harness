package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.MemoryService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 写类工具：把「用户的使用习惯 / 偏好」记入全局记忆，跨会话生效。
 *
 * <p>刻意做成 {@code CAP_WRITE} 而不是信息类：记忆会被注入到<b>后续所有对话</b>的系统提示，
 * 属于会长期改变系统行为的写入，因此必须走 Ask 审批（用户在工具卡上先看到将记录什么再批准）。
 * 这也符合本项目的既定取向：权限分级下「改文件」要审批，那么「改模型长期行为」更应审批。
 *
 * <p>只记稳定偏好、不记任务细节：单次行为（「这次用了 npm」）不等于偏好（「偏好 npm」），
 * 工具描述里明确要求「用户明确表达或多次重复出现」才记录，控制记忆总量。
 */
@Component
@RequiredArgsConstructor
public class MemorySaveTool implements Tool {

    /** 与 MemoryService 常量一致：单次调用最多记录条数（防止一轮塞入大量记忆）。 */
    private static final int MAX_ITEMS_PER_CALL = 3;

    private final MemoryService memoryService;

    @Override
    public String name() {
        return "memory_save";
    }

    @Override
    public String description() {
        return "把用户的长期偏好/使用习惯记入全局记忆（跨会话生效，后续对话都会参考）。"
                + "只记稳定、可复用的偏好，例如「偏好用 pnpm 而不是 npm」「注释用中文」「提交信息用中文且不加 emoji」「习惯先跑单测再提交」。"
                + "不要记录：任务型信息（本次要改哪个文件）、一次性的临时要求、对话内容的复述、密钥/口令等敏感信息。"
                + "判断标准：这条信息在『其它会话』里也依然成立且有用。用户明确表达或多次重复出现的偏好才值得记录；"
                + "单次、偶发的做法不要记录。每次最多 " + MAX_ITEMS_PER_CALL + " 条，单条不超过 "
                + MemoryService.MAX_CONTENT_CHARS + " 字，每条写成一个完整短句。"
                + "该调用需要用户确认后才会真正写入。";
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
                        "items",
                        Map.of(
                                "type",
                                "array",
                                "description",
                                "要记录的记忆列表，最多 " + MAX_ITEMS_PER_CALL + " 条",
                                "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "content",
                                                Map.of("type", "string", "description", "一句可读的偏好，如「前端包管理偏好使用 pnpm」"),
                                                "category",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "分类：preference 偏好 / habit 习惯 / env 环境约定 / tool 工具链")),
                                        "required",
                                        List.of("content"),
                                        "additionalProperties",
                                        false))),
                "required",
                List.of("items"),
                "additionalProperties",
                false);
    }

    /** 审批预览：让用户在批准前逐字看清将被记录的内容（只读计算，不写库）。 */
    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        JsonNode items = args == null ? null : args.get("items");
        if (items == null || !items.isArray() || items.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("将写入以下全局记忆（之后每次对话都会参考）：\n");
        int shown = 0;
        for (JsonNode item : items) {
            String content = item.path("content").asText("").trim();
            if (content.isEmpty()) {
                continue;
            }
            String category = item.path("category").asText(MemoryService.DEFAULT_CATEGORY);
            sb.append("\n+ [")
                    .append(MemoryService.categoryLabel(category))
                    .append("] ")
                    .append(content);
            shown++;
        }
        return shown == 0 ? null : sb.toString();
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        JsonNode items = args == null ? null : args.get("items");
        if (items == null || !items.isArray()) {
            return ToolResult.error("items 必须是数组，每项为 {content, category}");
        }
        if (items.isEmpty()) {
            return ToolResult.error("items 不能为空");
        }
        if (items.size() > MAX_ITEMS_PER_CALL) {
            return ToolResult.error("单次最多记录 " + MAX_ITEMS_PER_CALL + " 条记忆（当前 " + items.size() + " 条）。请只保留最值得长期记住的偏好。");
        }

        List<String> messages = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            if (item == null || !item.isObject()) {
                return ToolResult.error("items[" + i + "] 不是对象，应为 {content, category}");
            }
            String content = item.path("content").asText("");
            String category = item.path("category").asText(MemoryService.DEFAULT_CATEGORY);
            // ctx 可能为 null（内部链路/单测）：此时 userId 与 sessionId 都为 null = 不过滤
            Long sessionId = ctx == null ? null : ctx.sessionId();
            Long userId = ctx == null ? null : ctx.userId();
            try {
                messages.add("· " + memoryService.remember(content, category, sessionId, userId));
            } catch (Exception e) {
                // 单条失败（超长/敏感信息/分类非法）不吞掉：明确回传让模型自己修正措辞后重试
                messages.add("· 记录失败：" + e.getMessage());
            }
        }
        return ToolResult.ok(String.join("\n", messages));
    }
}
