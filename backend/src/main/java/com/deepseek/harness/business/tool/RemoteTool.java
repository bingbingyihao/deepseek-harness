package com.deepseek.harness.business.tool;

/**
 * 远程操作工具标记接口（ssh_exec / ssh_read / ssh_write / ssh_upload）。
 *
 * <p>为什么需要这个标记而不是复用 {@code capability()}：能力类别只区分「info/read/write」，
 * 但远程写操作与本地写操作的风险不是一个量级——
 *
 * <ul>
 *   <li>用户勾选「本次任务都允许」后，{@code trustWrite} 会放行后续所有 write 工具。
 *       若远程工具也吃这条规则，本地改文件时点的一次「允许」就等于把生产服务器的写权限也一起放开了。
 *   <li>因此审批链路上对 {@link RemoteTool} <b>无条件逐次询问</b>，不继承 {@code trustWrite}。
 * </ul>
 *
 * <p>这是「每一条远程命令都必须人工审核」这条产品约束的代码落点：靠前端隐藏按钮是不够的
 * （旧前端、直连 API 都能绕过），必须由后端强制。
 */
public interface RemoteTool extends Tool {

    /** 供审批卡片展示的目标服务器描述（如 prod-web（root@10.0.0.5:22））。 */
    String targetOf(ToolContext ctx);

    /** 该调用涉及的命令文本（用于风险分级与脱敏展示）；非命令类工具返回 null。 */
    default String commandOf(com.fasterxml.jackson.databind.JsonNode args) {
        return null;
    }
}
