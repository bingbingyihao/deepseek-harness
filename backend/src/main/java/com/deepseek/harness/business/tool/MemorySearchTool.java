package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.pojo.entity.AgentMemory;
import com.deepseek.harness.business.service.MemoryService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 只读工具：检索已记录的全局记忆。
 *
 * <p>存在意义是「按需加载」：常驻注入只放最常被确认的一小批（受字符预算约束），
 * 更早、更细的偏好留在这里由模型主动检索——沿用本项目 {@code builtin_workflow} 的既有思路：
 * 常驻内容只讲概要，细节按需拉取，避免系统提示被撑大。
 */
@Component
@RequiredArgsConstructor
public class MemorySearchTool implements Tool {

    private final MemoryService memoryService;

    @Override
    public String name() {
        return "memory_search";
    }

    @Override
    public String description() {
        return "检索全局记忆中已记录的用户长期偏好与习惯（关键词为空时返回全部）。"
                + "当你不确定用户的既有习惯（包管理器、代码风格、注释语言、提交规范、常用命令等）时，"
                + "先用本工具查一下，避免反复询问或按默认习惯猜测。";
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
                Map.of("keyword", Map.of("type", "string", "description", "检索关键词（可选；为空返回全部记忆）")),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String keyword = args == null ? "" : args.path("keyword").asText("");
        // ctx 可能为 null（内部链路/单测）：此时 userId 为 null = 不过滤。
        // 不能让工具因为缺上下文就抛 NPE —— 记忆检索失败不该打断对话。
        Long userId = ctx == null ? null : ctx.userId();
        List<AgentMemory> memories = memoryService.search(keyword, userId);
        if (memories.isEmpty()) {
            return ToolResult.ok(
                    keyword.isBlank()
                            ? "当前还没有记录任何全局记忆。"
                            : "没有匹配「" + keyword + "」的记忆。可换关键词，或用 memory_save 记录新的偏好（需用户确认）。");
        }
        StringBuilder sb = new StringBuilder("已记录的记忆（" + memories.size() + " 条）：");
        for (AgentMemory memory : memories) {
            sb.append("\n- [")
                    .append(MemoryService.categoryLabel(memory.getCategory()))
                    .append("] ")
                    .append(memory.getContent());
            if (memory.getEnabled() != null && memory.getEnabled() == 0) {
                sb.append("（已停用，不参与自动注入）");
            }
        }
        sb.append("\n\n提示：这些是历史偏好记录，与用户当前明确要求冲突时以当前要求为准。");
        return ToolResult.ok(sb.toString());
    }
}
