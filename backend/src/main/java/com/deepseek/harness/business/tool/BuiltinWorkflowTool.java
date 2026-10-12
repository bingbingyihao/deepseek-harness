package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 信息类工具：查询内置能力清单，或按需加载某个能力的详细执行流程。
 *
 * <p>设计意图：把「有哪些内置能力」与「某个能力具体怎么做」拆开——
 * 前者常驻系统提示（很短，只讲触发时机），后者放在这里由模型在真正要做时按需拉取。
 * 这样既不会让系统提示膨胀，也避免了模型在无关任务里被一大堆流程细节干扰。
 *
 * <p>归 {@code CAP_INFO}：只读内置常量、不改工作区，只读权限下也应可用。
 */
@Component
public class BuiltinWorkflowTool implements Tool {

    public static final String NAME = "builtin_workflow";

    /** {@code action} 的合法取值。 */
    private static final String ACTION_LIST = "list";

    private static final String ACTION_PLAYBOOK = "playbook";

    private static final List<String> ACTIONS = List.of(ACTION_LIST, ACTION_PLAYBOOK);

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "查询内置能力（代码安全检查 / 单元测试 / 功能测试 / Git 提交检查 / 代码优化 / 安全缺陷修复 等）"
                + "的清单与执行要点。action=list 列出全部能力与触发时机；"
                + "action=playbook 并指定 id，返回该功能的详细执行步骤清单（真正要做这件事之前调用一次，按清单执行）。"
                + "不需要这些能力时不要调用本工具。";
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
                Map.ofEntries(
                        Map.entry(
                                "action",
                                Map.of("type", "string", "description", "list（默认）= 列出全部内置能力；playbook = 取指定功能的详细执行步骤")),
                        Map.entry(
                                "id",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "功能代号，action=playbook 时必填（见 action=list 的结果）："
                                                + String.join(" / ", BuiltinWorkflows.ids())))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String action = text(args, "action");
        if (action == null || action.isBlank()) {
            action = ACTION_LIST;
        }
        String normalized = action.trim().toLowerCase(java.util.Locale.ROOT);
        if (!ACTIONS.contains(normalized)) {
            return ToolResult.error("action 不合法: " + action + "（可用 " + String.join(" / ", ACTIONS) + "）");
        }
        if (ACTION_PLAYBOOK.equals(normalized)) {
            return playbook(text(args, "id"));
        }
        return overview();
    }

    /** 能力总览：代号 + 名称 + 承载方式 + 触发时机。 */
    private ToolResult overview() {
        StringBuilder sb = new StringBuilder("内置能力清单：\n\n");
        for (BuiltinWorkflows.Workflow workflow : BuiltinWorkflows.all()) {
            sb.append("- ")
                    .append(workflow.id())
                    .append("（")
                    .append(workflow.name())
                    .append("）\n");
            sb.append("  用法：")
                    .append(
                            workflow.hasDedicatedTool()
                                    ? "直接调用 " + workflow.tool() + " 工具完成"
                                    : "调用本工具取 playbook 后按清单执行（复用已有读写/命令/搜索工具）")
                    .append("\n");
            sb.append("  说明：").append(workflow.summary()).append("\n");
            sb.append("  触发时机：").append(workflow.trigger()).append("\n");
        }
        sb.append("\n要执行其中某项时，建议先取它的 playbook（action=playbook, id=代号）再动手。");
        return ToolResult.ok(sb.toString());
    }

    /** 单个功能的详细流程。 */
    private ToolResult playbook(String id) {
        if (id == null || id.isBlank()) {
            return ToolResult.error("action=playbook 时必须提供 id（可用：" + String.join(" / ", BuiltinWorkflows.ids()) + "）");
        }
        BuiltinWorkflows.Workflow workflow = BuiltinWorkflows.byId(id);
        if (workflow == null) {
            return ToolResult.error("未知的内置能力代号: " + id + "（可用：" + String.join(" / ", BuiltinWorkflows.ids()) + "）");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(workflow.name()).append("】执行清单\n");
        sb.append("代号：").append(workflow.id()).append("\n");
        sb.append("触发时机：").append(workflow.trigger()).append("\n");
        sb.append("说明：").append(workflow.summary()).append("\n");
        if (workflow.hasDedicatedTool()) {
            sb.append("承载工具：").append(workflow.tool()).append("\n");
        } else {
            sb.append("承载方式：由你按下列要点自主执行（复用已有读写/命令/搜索工具，无需额外工具）\n");
        }
        sb.append("\n").append(workflow.guidance()).append("\n\n");
        sb.append("执行完成后请按清单要求向用户汇报结果与验证情况；范围与结论都要如实，不要夸大。");
        return ToolResult.ok(sb.toString());
    }

    /** 读取可选字符串参数（缺失返回 null）。 */
    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
