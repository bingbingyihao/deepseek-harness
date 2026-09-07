package com.deepseek.harness.business.pojo.dto;

import lombok.Data;

/** Ask 工具审批请求体。 */
@Data
public class ToolDecisionDTO {

    /** 审批请求 id（SSE tool_ask 事件中下发）。 */
    private Long askId;

    /** 是否允许执行该工具。 */
    private boolean approved;

    /** 允许的同时置位「本次任务都允许」，后续写类工具不再逐次询问。 */
    private boolean alwaysAllow;
}
