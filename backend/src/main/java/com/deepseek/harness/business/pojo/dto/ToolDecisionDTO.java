package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/**
 * Ask 工具审批请求体。
 *
 * <p>{@link #action} 是三态而非布尔：因为「拒绝」与「我来执行」对模型的含义完全相反——
 * 前者是「换个方案」，后者是「命令已被用户处理，请自行验证结果」。用布尔会把两者压平成同一个信号，
 * 模型就无法正确决定下一步。
 *
 * <p>枚举值：
 *
 * <ul>
 *   <li>{@code allow}：允许 agent 执行（默认）。
 *   <li>{@code manual}：用户自行在终端执行，agent 不执行、拿不到输出。
 *   <li>{@code deny}：拒绝执行。
 * </ul>
 *
 * <p>{@link #approved} 保留用于向后兼容：未传 {@code action} 时按它推导。
 */
@Data
public class ToolDecisionDTO {

    /** 审批请求 id（SSE tool_ask 事件中下发）。 */
    private Long askId;

    /** 三态动作：allow / manual / deny；为空时按 {@link #approved} 推导。 */
    private String action;

    /** 是否允许执行该工具（旧协议字段，保留兼容）。 */
    private boolean approved;

    /**
     * 允许的同时置位「本次任务都允许」，后续写类工具不再逐次询问。
     *
     * <p><b>远程工具会忽略该字段</b>：远程操作必须逐条人工确认，不继承「全部允许」
     * （见 {@code ChatStreamService#askIfNeeded}）。
     */
    private boolean alwaysAllow;

    /**
     * 用户手动执行后粘贴回来的终端输出（可选，配合 {@code action=manual} 的二次提交）。
     *
     * <p>允许为空——信息获取类命令（cat/df/journalctl）拿不到输出时 agent 无法继续分析，
     * 变更类命令（restart/apt）没有输出也没关系，agent 用只读命令验证状态即可。
     */
    private String manualOutput;
}
