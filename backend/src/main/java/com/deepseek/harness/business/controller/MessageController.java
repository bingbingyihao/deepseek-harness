package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.ExplainCommandDTO;
import com.deepseek.harness.business.pojo.dto.SendMessageDTO;
import com.deepseek.harness.business.pojo.dto.SupplementDTO;
import com.deepseek.harness.business.pojo.dto.ToolDecisionDTO;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.pojo.vo.PageVO;
import com.deepseek.harness.business.rate.RateLimitInterceptor;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.CommandExplainService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.SshAuditService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.config.AuthFilter;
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
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 消息 REST API（含 SSE 流式对话）。
 *
 * <p><b>本控制器的每个入口都以归属校验开头</b>：消息是会话的内容，
 * 隔离住会话却不隔离消息等于什么都没做——任何人拿到会话 id
 * 就能读全部对话、往里发消息、甚至中断别人的生成任务。
 *
 * <p>校验必须在<b>开流之前</b>完成：SSE 一旦返回 200 就再也改不了状态码，
 * 届时才发现的越权只能表现为「流里冒出一个错误事件」，既不好排查也不够明确。
 *
 * <h2>两种入口、两把尺子</h2>
 *
 * <ul>
 *   <li><b>只读</b>（列表、分页、状态、审计）：{@code sessionService.require(userId, sessionId)}；
 *       读 Agent 会话的历史本身无害，且前端两个页面互不干扰（列表已按 agent_id 过滤）；</li>
 *   <li><b>写入</b>（发消息、续播、停止、补充、审批、清空）：{@link #requireManageableSession}，
 *       在归属之外<b>额外要求「不属于任何 Agent」</b>。</li>
 * </ul>
 *
 * <p>为什么要分成两把尺子：Agent 会话与普通会话共用一张表，而本控制器不知道 Agent 上下文
 * （不注入 Agent 提示、不按技能白名单过滤、不与 Agent 权限取 min）。
 * 允许从本控制器写入 Agent 会话，就等于给了一条绕过 Agent 全部边界的通道。
 * 详见 {@link #requireManageableSession} 的说明。
 */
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
    /** 用户服务：仅用于取发起人登录名做统计快照。 */
    private final com.deepseek.harness.business.service.UserService userService;
    /** 并发生成名额的释放（占用在 RateLimitInterceptor，释放在这里，因为只有这里拿得到 emitter）。 */
    private final com.deepseek.harness.business.rate.ChatConcurrencyGuard chatConcurrencyGuard;

    /** 会话消息列表（按发送顺序；只能读自己的会话）。 */
    @GetMapping
    public ApiResult<ItemsVO<MessageVO>> list(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, sessionId);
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
            @RequestParam(required = false, defaultValue = "50") int limit,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, sessionId);
        return ApiResult.ok(messageService.pageBySession(sessionId, before, limit));
    }

    /** 会话是否正在生成（重连/刷新后用于判断后台任务状态）。 */
    @GetMapping("/current")
    public ApiResult<Map<String, Boolean>> current(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, sessionId);
        return ApiResult.ok(Map.of("running", chatStreamService.isRunning(sessionId)));
    }

    /** 清空会话的全部消息（保留会话与工作区；进行中的后台生成会被中断）。 */
    @DeleteMapping
    public ApiResult<Void> clear(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
        sessionService.clearMessages(sessionId);
        return ApiResult.ok();
    }

    /**
     * 管理模式接口的准入校验：<b>会话必须属于当前用户，且不属于任何 Agent</b>。
     *
     * <h2>为什么要多这一条「不属于任何 Agent」</h2>
     *
     * <p>Agent 会话与普通会话共用 {@code chat_session} 表（见 {@code ChatSession#agentId}），
     * 而本控制器的归属校验只看 {@code user_id}。于是出现一条真实的绕过路径：
     * 使用者先在自己的 Agent 页建一个会话（他当然是 {@code user_id} 本人），
     * 然后拿这个 id 直接调<b>本控制器</b>的发消息接口 ——
     * {@code sessionService.require(userId, id)} 会通过，但这条链路<b>不知道 Agent 上下文</b>：
     * 不注入 Agent 的系统提示、不按 Agent 的技能白名单过滤、不与 Agent 的权限上限取 min。
     * 等于用一个普通对话把 Agent 的全部边界绕开。
     *
     * <p>这个洞是在端到端实测中发现的（先建 Agent 会话，再用老接口发消息，SSE 真的起来了）。
     * 它印证了「只在一个入口做校验」是不够的——<b>同一条数据有第二条写入路径时，
     * 那条路径必须被显式关掉</b>，而不是指望「前端不会那么调」。
     *
     * <p>Agent 会话的读写请走 {@code /api/v1/agent-chat/**}（那里会做完整的 Agent 校验）。
     * 用 404 而不是 403：与管理模式其余归属校验保持同一语义，不额外泄漏「这条是 Agent 会话」。
     */
    private void requireManageableSession(Long userId, Long sessionId) {
        ChatSession session = sessionService.require(userId, sessionId);
        if (session.getAgentId() != null) {
            throw new BizException(404, "会话不存在");
        }
    }

    /**
     * 续播：接入当前正在后台生成的回合（按游标回放缺失事件 + 实时增量），无任务则空流结束。
     *
     * <p>显式设置 {@code X-Accel-Buffering: no} 响应头：nginx 读到该头会自动关闭对该响应的
     * 缓冲，即便部署环境的反代没配 {@code proxy_buffering off} 也能保持流式透传
     * （该头是响应头，由上游设置、nginx 读取）。
     *
     * <p><b>游标来源有两处，取其一</b>：
     * <ul>
     *   <li>查询参数 {@code cursor}（形如 {@code <runId>-<seq>}）：前端上一次收到的最大事件游标；
     *   <li>请求头 {@code Last-Event-ID}：浏览器 {@code EventSource} 的标准续播语义，
     *       用 fetch 手写解析的客户端不会自动带，但留着可与标准实现互通。
     * </ul>
     * 都不带（或格式不合法）时按「新客户端」处理，回放当前可用的全部事件，保持旧行为不变。
     *
     * <p>{@code loaded=true} 表示调用方<b>刚刚拉过该会话的消息列表</b>（切走又切回的典型路径）：
     * 它手上已经有本轮已落库的过程行，续播应从「已落库水位」开始，否则同一段思考与工具卡
     * 会在界面上出现两遍（这正是「输出增量之后又整轮重放」的成因）。
     */
    @GetMapping(value = "/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(
            @PathVariable Long sessionId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false, defaultValue = "false") boolean loaded,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            jakarta.servlet.http.HttpServletRequest request,
            HttpServletResponse response) {
        // 续播会把正在生成的增量实时推给调用方，归属校验必须在开流之前
        requireManageableSession(userId, sessionId);
        disableProxyBuffering(response);
        long[] parsed = parseCursor(cursor == null || cursor.isBlank() ? lastEventId : cursor);
        SseEmitter emitter = chatStreamService.resume(sessionId, parsed[0], parsed[1], loaded);
        // SSE 连接名额由 RateLimitInterceptor 占用，这里负责转交给 emitter 的关闭回调。
        // 必须先 markHandedOver 再注册回调：漏了前者，afterCompletion 会在异步刚开启时
        // 就把名额还回去（长连接还在跑，等于放宽了限额）。
        RateLimitInterceptor.markHandedOver(request);
        releaseSseSlotWhenDone(emitter, request);
        // 确认交接：回调已经挂上，释放责任正式转移给它们。
        // 若某条路径没走到这一步，afterCompletion 会兜底释放（见 RateLimitInterceptor）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.confirmHandedOver(request);
        // 顺序很重要：**先注册释放回调，再收尾**。
        //
        // resume 在「没有进行中任务」时不自己 complete，而是打一个待收尾标记
        // （原因见 ChatStreamService#resume 的注释：先 complete 会让随后注册的
        // onCompletion 永不触发，名额裸泄漏）。这里挂完回调之后才真正结束它，
        // 这样释放一定能执行。
        // 若这条流没有进行中任务，它会被立即收尾。
        //
        // 此时必须**撤销交接**：SseEmitter 的 onCompletion 依赖 Spring 的异步上下文，
        // 对「立即 complete」的流不保证触发（见 SseEmitterCallbackProbe 的实测结论）。
        // 不撤销的话「已确认交接」就是空头支票，名额只能等 Redis 的 30 分钟 TTL 恢复
        // ——那正是「连接数只涨不落」的机制。
        //
        // 撤销之后由拦截器的 afterCompletion 兜底释放（它一定会执行）。
        // 对真正存活的长连接不撤销：那条路径上回调能挂上，且不能提前归还名额。
        if (chatStreamService.completeIfIdle(emitter)) {
            RateLimitInterceptor.revokeHandover(request);
        }
        return emitter;
    }

    /**
     * 给 SSE 连接的三条终止路径都挂上「释放连接名额」。
     *
     * <p>与并发生成名额同理：只挂 {@code onCompletion} 会漏掉「浏览器直接关页面」
     * （走 {@code onError}）与「服务端超时」（走 {@code onTimeout}），
     * 泄漏的名额会让用户再也开不了新的事件流。
     *
     * <p>释放走 {@code Lease#releaseOnce()}：emitter 的三条回调可能同时触发，
     * 拦截器的 {@code afterCompletion} 也会兜一次，因此必须幂等。
     */
    private void releaseSseSlotWhenDone(SseEmitter emitter, jakarta.servlet.http.HttpServletRequest request) {
        com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease lease =
                leaseOf(request, com.deepseek.harness.business.rate.RateLimitInterceptor.SSE_SLOT_LEASE);
        if (lease == null) {
            // 没有占用名额（如续播路径未占位）：不注册任何回调，避免空转
            return;
        }
        Runnable release = lease::releaseOnce;
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(e -> release.run());
    }

    /** 从请求属性取出名额租约；不存在或类型不符时返回 {@code null}。 */
    private static com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease leaseOf(
            jakarta.servlet.http.HttpServletRequest request, String attr) {
        if (request == null) {
            return null;
        }
        Object lease = request.getAttribute(attr);
        return lease instanceof com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease l ? l : null;
    }

    /**
     * 解析续播游标 {@code <runId>-<seq>}。
     *
     * <p>为什么游标要带 runId：seq 只在单轮内单调，换一轮就从 1 重新开始；
     * 若只带 seq，客户端拿「上一轮第 120 号」来续播新一轮时，后端会把新一轮前 120 条当成已收到而跳过。
     *
     * <p>兼容三种写法：{@code <runId>-<seq>}（当前格式）、纯数字（旧客户端/标准 Last-Event-ID 的 seq）、
     * 其他非法值——后两者一律按「没有游标」处理（返回 {0,0}），回放全部可用事件，
     * 宁可多回放一段再由前端去重，也不能因为解析失败让续播完全不可用。
     */
    private static long[] parseCursor(String raw) {
        if (raw == null || raw.isBlank()) {
            return new long[] {0L, 0L};
        }
        String value = raw.trim();
        int dash = value.lastIndexOf('-');
        try {
            if (dash > 0) {
                long runId = Long.parseLong(value.substring(0, dash));
                long seq = Long.parseLong(value.substring(dash + 1));
                if (runId > 0 && seq > 0) {
                    return new long[] {runId, seq};
                }
                return new long[] {0L, 0L};
            }
            long seq = Long.parseLong(value);
            // 只有序号没有 runId：无法判断是否属于本轮，交给 Run.attach 按「跨轮」处理
            return new long[] {0L, Math.max(seq, 0L)};
        } catch (NumberFormatException e) {
            // 非数字（如上游写的别的东西）：当作没有游标，回放全部，不至于让续播直接失败
            log.debug("忽略无法解析的续播游标: {}", raw);
            return new long[] {0L, 0L};
        }
    }

    /** 发送消息：返回 SSE 事件流（text/event-stream）。 */
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(
            @PathVariable Long sessionId,
            @Valid @RequestBody SendMessageDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            jakarta.servlet.http.HttpServletRequest request,
            HttpServletResponse response) {
        // 归属校验必须在开流之前：这是「向别人会话写数据」，比读更严重
        requireManageableSession(userId, sessionId);
        disableProxyBuffering(response);
        String content = dto.getContent() == null ? "" : dto.getContent();
        log.info("收到会话 {} 的流式对话请求（前 200 字）: {}", sessionId, abbreviate(content));
        // userId 既用于归属判定（上面已校验），也用于 token 消耗记录。
        // 登录校验关闭时该属性不存在，此时 username 为 null，统计里归入「(未记录)」。
        SseEmitter emitter = chatStreamService.stream(sessionId, content, userId, usernameOf(userId));
        // 并发生成名额由 RateLimitInterceptor 在 preHandle 里占用（它拿不到 emitter，
        // 只能打标记），这里负责把名额转交给 emitter 的关闭回调：三条终止路径都要释放，
        // 否则「浏览器直接关页面」这条最常见的路径不会归还名额，用户会被永久限流。
        //
        // 必须先 markHandedOver：它告诉 afterCompletion「这条流会被 emitter 自己释放」，
        // 否则拦截器会在异步刚开启时就提前归还名额（任务仍在跑，等于放宽了限额）。
        RateLimitInterceptor.markHandedOver(request);
        releaseChatSlotWhenDone(emitter, request);
        // 确认交接：回调已经挂上，释放责任正式转移给它们。
        // 若某条路径没走到这一步，afterCompletion 会兜底释放（见 RateLimitInterceptor）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.confirmHandedOver(request);
        return emitter;
    }

    /**
     * 给 SSE 的三种终止路径都挂上「释放并发名额」。
     *
     * <p>为什么三条都要挂：{@code onCompletion} 只在正常完成时触发；
     * 浏览器直接关闭页面对应的是 {@code onError} 或 {@code onTimeout}。
     * 只挂一条就会出现「用户关了几个页面后再也发不了消息」。
     *
     * <p>释放必须幂等：三条回调可能同时触发，拦截器的 {@code afterCompletion} 也会兜一次。
     * 由 {@code Lease#releaseOnce()} 统一保证「一次占位只减一次」。
     */
    private void releaseChatSlotWhenDone(SseEmitter emitter, jakarta.servlet.http.HttpServletRequest request) {
        com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease lease =
                leaseOf(request, com.deepseek.harness.business.rate.RateLimitInterceptor.CHAT_SLOT_LEASE);
        if (lease == null) {
            // 没有占用名额（如限流总开关关闭）：不注册回调，避免空转
            return;
        }
        Runnable release = lease::releaseOnce;
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(e -> release.run());
    }

    /** 取发起人登录名（统计快照用）；查不到时返回 null，绝不影响对话本身。 */
    private String usernameOf(Long userId) {
        if (userId == null) {
            return null;
        }
        try {
            var user = userService.findById(userId);
            return user == null ? null : user.getUsername();
        } catch (Exception e) {
            return null;
        }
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
    public ApiResult<String> explainCommand(
            @PathVariable Long sessionId,
            @Valid @RequestBody ExplainCommandDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
        // refresh=true 时跳过进程内 LRU 缓存，用于「重新解释」或换模型后重问
        String explanation =
                commandExplainService.explain(dto.getCommand(), Boolean.TRUE.equals(dto.getRefresh()), userId);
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
    public ApiResult<Map<String, Object>> supplement(
            @PathVariable Long sessionId,
            @RequestBody SupplementDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
    public ApiResult<Void> submitManualOutput(
            @PathVariable Long sessionId,
            @RequestBody ToolDecisionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
    public ApiResult<List<Map<String, Object>>> pendingManual(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
        return ApiResult.ok(chatStreamService.pendingManual(sessionId));
    }

    /** 本会话的远程操作审计清单（命令、风险等级、执行者、退出码）。 */
    @GetMapping("/ssh-audit")
    public ApiResult<List<Map<String, Object>>> sshAudit(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
    public ApiResult<String> sshSummary(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
    public ApiResult<Void> stop(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
    public ApiResult<Void> decideTool(
            @PathVariable Long sessionId,
            @RequestBody ToolDecisionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, sessionId);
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
