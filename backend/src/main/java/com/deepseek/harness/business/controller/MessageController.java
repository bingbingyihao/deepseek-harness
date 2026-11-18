package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.ExplainCommandDTO;
import com.deepseek.harness.business.pojo.dto.SendMessageDTO;
import com.deepseek.harness.business.pojo.dto.SupplementDTO;
import com.deepseek.harness.business.pojo.dto.ToolDecisionDTO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.pojo.vo.PageVO;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.CommandExplainService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.common.ApiResult;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 消息 REST API（含 SSE 流式对话）。 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/messages")
@RequiredArgsConstructor
@Slf4j
public class MessageController {

    private final MessageService messageService;
    private final ChatStreamService chatStreamService;
    private final CommandExplainService commandExplainService;
    private final SessionService sessionService;
    private final SshAuditService sshAuditService;

    /** 会话消息列表（按发送顺序）。 */
    @GetMapping
    public ApiResult<ItemsVO<MessageVO>> list(@PathVariable Long sessionId) {
        return ApiResult.ok(new ItemsVO<>(messageService.listBySession(sessionId)));
    }

    /**
     * 分页读取会话消息（游标分页，从最新往更早翻）。
     *
     * <p>不传 before 时返回最近一页；之后用响应里的 nextBefore 继续取更早的。
     * 前端首屏走这个接口，长会话不再一次性拉全量。
     *
     * <p>保留上面的全量接口：导出、统计、以及「续播后与服务端对齐」等场景仍需要完整列表。
     */
    @GetMapping("/page")
    public ApiResult<PageVO<MessageVO>> page(
            @PathVariable Long sessionId,
            @RequestParam(required = false) Long before,
            @RequestParam(required = false, defaultValue = "50") int limit) {
        sessionService.require(sessionId);
        return ApiResult.ok(messageService.pageBySession(sessionId, before, limit));
    }

    /**
     * 会话内全部「用户提问」的锚点清单（右侧提问导航用）。
     *
     * <p>消息正文改成游标分页后，前端首屏只有最近一页；若提问导航仍按已加载消息生成，
     * 长会话就只能显示最后几条提问。这个接口一次给出全部提问的轻量摘要，
     * 与正文分页相互独立。
     */
    @GetMapping("/questions")
    public ApiResult<List<Map<String, Object>>> questions(@PathVariable Long sessionId) {
        sessionService.require(sessionId);
        return ApiResult.ok(messageService.questionAnchors(sessionId));
    }

    /** 会话是否正在生成（重连/刷新后用于判断后台任务状态）。 */
    @GetMapping("/current")
    public ApiResult<Map<String, Boolean>> current(@PathVariable Long sessionId) {
        return ApiResult.ok(Map.of("running", chatStreamService.isRunning(sessionId)));
    }

    /** 清空会话的全部消息（保留会话与工作区；进行中的后台生成会被中断）。 */
    @DeleteMapping
    public ApiResult<Void> clear(@PathVariable Long sessionId) {
        sessionService.clearMessages(sessionId);
        return ApiResult.ok();
    }

    /**
     * 续播：接入当前正在后台生成的回合（回放已产生事件 + 实时增量），无任务则空流结束。
     *
     * <p>显式设置 {@code X-Accel-Buffering: no} 响应头：nginx 读到该头会自动关闭对该响应的
     * 缓冲，即便部署环境的反代没配 {@code proxy_buffering off} 也能保持流式透传
     * （该头是响应头，由上游设置、nginx 读取）。
     */
    @GetMapping(value = "/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(@PathVariable Long sessionId, HttpServletResponse response) {
        disableProxyBuffering(response);
        return chatStreamService.resume(sessionId);
    }

    /** 发送消息：返回 SSE 事件流（text/event-stream）。 */
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(
            @PathVariable Long sessionId, @Valid @RequestBody SendMessageDTO dto, HttpServletResponse response) {
        disableProxyBuffering(response);
        String content = dto.getContent() == null ? "" : dto.getContent();
        log.info("收到会话 {} 的流式对话请求（前 200 字）: {}", sessionId, abbreviate(content));
        return chatStreamService.stream(sessionId, content);
    }

    /**
     * 关闭中间层的响应缓冲（见 docs/api.md 的 SSE 章节）。
     *
     * <p>{@code X-Accel-Buffering} 是「响应头」：由上游（本服务）设置、由 nginx 读取，
     * 因此这里设置才有效；在 nginx 侧用 {@code proxy_set_header} 发请求头是无效写法。
     * 同时用 {@code Cache-Control: no-cache} 避免中间层缓存这条长连接响应。
     */
    private static void disableProxyBuffering(HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
    }

    /** 「AI 解释命令」：让模型解释一条 Shell 命令（工具卡与远程审批卡使用）。 */
    @PostMapping("/explain-command")
    public ApiResult<String> explainCommand(@PathVariable Long sessionId, @Valid @RequestBody ExplainCommandDTO dto) {
        sessionService.require(sessionId);
        // refresh=true 时跳过进程内 LRU 缓存，用于「重新解释」或换模型后重问
        String explanation = commandExplainService.explain(dto.getCommand(), Boolean.TRUE.equals(dto.getRefresh()));
        return ApiResult.ok(explanation);
    }

    /**
     * 生成过程中追加补充说明（不必先中断再重发）。
     *
     * <p>内容会落库为一条 user 消息，并在下一个轮次边界注入模型上下文；
     * agent 在下一轮即可看到并调整方向，已完成的部分不必重做。
     *
     * <p>无进行中的生成任务时返回 {@code applied=0}，由前端提示用户改为正常发送。
     */
    @PostMapping("/supplement")
    public ApiResult<Map<String, Object>> supplement(@PathVariable Long sessionId, @RequestBody SupplementDTO dto) {
        sessionService.require(sessionId);
        int applied = chatStreamService.supplement(sessionId, dto.getContent());
        return ApiResult.ok(Map.of("applied", applied, "running", chatStreamService.isRunning(sessionId)));
    }

    /**
     * 提交「我来执行」后的终端输出（用户把命令在自己终端跑完，把结果粘回来）。
     *
     * <p>为什么需要：信息获取类命令（cat / df / journalctl）如果 agent 拿不到输出就<b>无法继续分析</b>，
     * 只能再发一条只读命令、再要一次审批。允许回填能让排查流程顺畅走完。
     * 变更类命令（restart / apt install）没有输出也无妨，agent 会用只读命令验证状态。
     *
     * <p>输出同样会先脱敏再入库（见 {@code CommandMask}），避免审计表变成明文口令清单。
     */
    @PostMapping("/manual-output")
    public ApiResult<Void> submitManualOutput(@PathVariable Long sessionId, @RequestBody ToolDecisionDTO dto) {
        chatStreamService.attachManualOutput(sessionId, dto.getAskId(), dto.getManualOutput());
        return ApiResult.ok();
    }

    /**
     * 本会话「待用户手动执行」的命令清单（供前端显眼提醒）。
     *
     * <p>用户点了「我来执行」后可能切走/忘了跑，而 agent 已经在用只读命令验证状态，
     * 于是双方对「到底跑没跑」产生错位。有这份清单，用户能自己核对还有哪些没落地。
     */
    @GetMapping("/pending-manual")
    public ApiResult<List<Map<String, Object>>> pendingManual(@PathVariable Long sessionId) {
        return ApiResult.ok(chatStreamService.pendingManual(sessionId));
    }

    /** 本会话的远程操作审计清单（命令、风险等级、执行者、退出码）。 */
    @GetMapping("/ssh-audit")
    public ApiResult<List<Map<String, Object>>> sshAudit(@PathVariable Long sessionId) {
        sessionService.require(sessionId);
        return ApiResult.ok(sshAuditService.listBySession(sessionId).stream()
                .map(row -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", row.getId());
                    item.put("serverName", row.getServerName());
                    item.put("command", row.getCommand());
                    item.put("riskLevel", row.getRiskLevel());
                    item.put("executor", row.getExecutor());
                    item.put("exitCode", row.getExitCode());
                    item.put("note", row.getNote());
                    item.put("createdAt", row.getCreatedAt());
                    return item;
                })
                .toList());
    }

    /**
     * 会话的远程操作总结（由代码从审计表确定性生成，不是模型自述）。
     *
     * <p>模型会漏报（上下文被截断后忘了前面做过什么）、会美化（把「试了三次都没起来」写成「已完成」），
     * 而这份总结逐条列出实际执行过的命令、退出码、影响面与回滚提示，可逐项核对。
     */
    @GetMapping("/ssh-summary")
    public ApiResult<String> sshSummary(@PathVariable Long sessionId) {
        sessionService.require(sessionId);
        return ApiResult.ok(sshAuditService.buildSummary(sessionId));
    }

    private static String abbreviate(String text) {
        if (text == null || text.length() <= 200) {
            return text == null ? "" : text;
        }
        return text.substring(0, 200) + "…";
    }

    /** 中断当前正在执行的生成任务（用户点击「停止」）。 */
    @PostMapping("/stop")
    public ApiResult<Void> stop(@PathVariable Long sessionId) {
        boolean stopped = chatStreamService.cancel(sessionId);
        log.info("会话 {} 的中断请求: {}", sessionId, stopped ? "已执行" : "无进行中的任务");
        return ApiResult.ok();
    }

    /**
     * Ask 权限：处理工具调用的人工审批。
     *
     * <p>支持三态动作（allow / manual / deny）：{@code manual} 表示用户自己在终端执行、
     * agent 不执行但继续排查；可同时附带用户粘贴回来的终端输出。
     */
    @PostMapping("/tool-decisions")
    public ApiResult<Void> decideTool(@PathVariable Long sessionId, @RequestBody ToolDecisionDTO dto) {
        chatStreamService.decideTool(
                sessionId,
                dto.getAskId(),
                dto.getAction(),
                dto.isApproved(),
                dto.isAlwaysAllow(),
                dto.getManualOutput());
        return ApiResult.ok();
    }
}
