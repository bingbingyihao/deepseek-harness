package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.business.service.AgentChatService;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.ConfigService;
import com.deepseek.harness.business.service.ContextCompressService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Agent 对话页 REST API（<b>面向被授权使用者，不要求 admin</b>）。
 *
 * <h2>路径刻意与 {@code /api/v1/admin/agents} 分开</h2>
 *
 * <p>管理端是「造 Agent、发给谁」；本类只有「用 Agent 聊天」。
 * 两者混在一个 RequestMapping 前缀下时，最容易发生的是「新加一个方法忘了它该归哪一边」——
 * 而 admin 前缀的默认保护是<b>前缀级</b>的，放错了就等于把一个用户接口挂上了管理权限检查，
 * 或者更糟：把一个管理接口挂进了用户前缀。
 *
 * <h2>本类<b>不做</b>的事</h2>
 *
 * <p>不建会话、不判权限、不推进生成——全部委托给 {@code AgentChatService} 与
 * {@code ChatStreamService}。Controller 只负责「从请求里取参数、把结果包成 ApiResult」。
 * 这样每个接口的鉴权都落在服务层<b>唯一一处</b>，不会因为某个 Controller 忘了调而漏。
 *
 * <h2>对话本身复用老接口的几个</h2>
 *
 * <p>发消息（SSE）、停止、续播走的是同一批既有实现，只是入口不同：
 * 本类提供 {@code POST /{agentId}/sessions/{sessionId}/messages}，
 * 内部转调 {@code ChatStreamService#streamForAgent}。
 * <b>为什么不直接让前端调老的 {@code /sessions/{id}/messages}</b>：
 * 那条路径不知道 Agent 上下文（技能白名单、权限上限、提示注入），
 * 走它等于绕过了整个 Agent 边界。
 */
@RestController
@RequestMapping("/api/v1/agent-chat")
@RequiredArgsConstructor
@Slf4j
public class AgentChatController {

    private final AgentChatService agentChatService;
    private final ChatStreamService chatStreamService;
    private final ConfigService configService;
    /** 手动压缩上下文：与 {@code ContextController} 共用同一份实现，避免两套摘要口径。 */
    private final ContextCompressService contextCompressService;

    private final SessionService sessionService;
    private final MessageService messageService;
    private final UserService userService;

    /**
     * 我能用的 Agent 列表（对话页左侧栏）。
     *
     * <p>只回展示需要的字段：<b>不回 systemPrompt</b>——那是「这个 Agent 怎么被设定」的
     * 实现细节，使用者只需要知道它是干什么的。想改提示词的人应该去管理端。
     */
    @GetMapping("/agents")
    public ApiResult<ItemsVO<Map<String, Object>>> agents(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<Map<String, Object>> items = agentChatService.listUsableAgents(userId).stream()
                .map(this::agentCard)
                .toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /**
     * Agent 对话页的初始化信息：Agent 卡片 + 可选模型 + 能力上限说明。
     *
     * <p>模型列表取自使用者自己的提供商配置（他能不能用某个模型，取决于他配了哪些渠道），
     * 但会被 Agent 的 {@code defaultModel} 影响默认选中项。
     */
    @GetMapping("/agents/{agentId}/options")
    public ApiResult<Map<String, Object>> options(
            @PathVariable Long agentId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 管理员可以预览任意 Agent（含草稿与下架）：他在后台改完配置，
        // 需要先确认跑起来什么效果，而不是等发布之后才发现改错了。
        // 非管理员走同一条路径时 isAdmin=false，行为与之前完全一致。
        boolean isAdmin = isAdmin(userId);
        Agent agent = agentChatService.getAgentForPreview(userId, agentId, isAdmin);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent", agentCard(agent == null ? minimalAgent(agentId) : agent));
        if (agent != null) {
            out.put("defaultModel", agent.getDefaultModel());
            // 权限上限也明确告诉前端：「你在这个页面上最多能做到什么」。
            // 页面不据此做安全判断（判断在后端），只用来把超出的选项置灰，减少无谓的点击。
            out.put("permissionCeiling", agent.getPermission());
        }
        // 可选模型 = 使用者自己的提供商列表（与顶栏模型下拉同源，避免两处行为不一致）
        ConfigVO config = configService.get(userId);
        out.put(
                "models",
                config.getOptions() == null ? List.of() : config.getOptions().get("models"));
        out.put("currentModel", config.getModel());
        out.put("permissions", Permissions.ORDERED_VALUES);
        return ApiResult.ok(out);
    }

    /** 该 Agent 下我的会话列表。 */
    @GetMapping("/agents/{agentId}/sessions")
    public ApiResult<ItemsVO<AgentChatService.ChatSessionView>> sessions(
            @PathVariable Long agentId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<SessionVO> rows = agentChatService.listSessions(userId, agentId, isAdmin(userId));
        // 列表不逐个判「是否只读」：那个状态由 Agent 统一决定，前端拿 options 里的状态即可。
        // 这里固定 readOnly=false 只是为了复用同一个视图类型，实际取值以 options 为准。
        List<AgentChatService.ChatSessionView> items = rows.stream()
                .map(s -> new AgentChatService.ChatSessionView(s, false))
                .toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 新建对话（自动在 Agent 目录下建独立子目录）。 */
    @PostMapping("/agents/{agentId}/sessions")
    public ApiResult<AgentChatService.ChatSessionView> createSession(
            @PathVariable Long agentId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(agentChatService.createSession(userId, agentId, isAdmin(userId)));
    }

    /** 会话详情（含历史消息）。 */
    @GetMapping("/agents/{agentId}/sessions/{sessionId}")
    public ApiResult<Map<String, Object>> session(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        AgentChatService.ChatSessionView view =
                agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session", view.session());
        out.put("readOnly", view.readOnly());
        out.put("messages", messageService.listBySession(sessionId));
        return ApiResult.ok(out);
    }

    /**
     * 发消息（SSE 流式）。
     *
     * <p><b>所有校验都在开流之前完成</b>：SSE 一旦返回 200 就改不了状态码，
     * 届时才发现的越权只能表现为「流里冒出一个错误事件」，既不好排查也不够明确
     * （与 {@code MessageController#send} 的理由相同）。
     *
     * <p>请求体只接受一个 {@code content} 和一个可选的 {@code model}：
     * 前者是用户输入，后者是本次对话页选中的模型。其余一切（权限、技能、工具）
     * 都由服务端按 Agent 配置决定，<b>不接受客户端指定</b>。
     */
    @PostMapping("/agents/{agentId}/sessions/{sessionId}/messages")
    public SseEmitter send(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestBody(required = false) SendDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            HttpServletRequest request,
            HttpServletResponse response) {
        // 一次性完成全部校验：授权 + 会话归属 + Agent 是否仍可对话 + 技能解析
        // 传 isAdmin：管理员在后台「体验」时可能面对草稿/已下架的 Agent，
        // 若按被授权使用者处理会被 409 拦下，「体验」就只剩一个空页面。
        AgentChatService.SendContext ctx = agentChatService.prepareSend(userId, agentId, sessionId, isAdmin(userId));
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        String content = dto == null || dto.content() == null ? "" : dto.content();
        String model = dto == null || dto.model() == null ? null : dto.model().trim();
        log.info("Agent {} 会话 {} 收到流式对话请求（前 200 字）: {}", agentId, sessionId, abbreviate(content));
        SseEmitter emitter = chatStreamService.streamForAgent(
                sessionId, content, userId, usernameOf(userId), ctx.agent(), ctx.skills(), model);
        // 并发生成名额的释放交给 emitter 的关闭回调（三条终止路径都要释放），
        // 与 MessageController#send 保持完全一致的写法。
        com.deepseek.harness.business.rate.RateLimitInterceptor.markHandedOver(request);
        releaseChatSlotWhenDone(emitter, request);
        // 确认交接：回调已经挂上，释放责任正式转移给它们。
        // 若某条路径没走到这一步，afterCompletion 会兜底释放（见 RateLimitInterceptor）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.confirmHandedOver(request);
        return emitter;
    }

    /** 停止当前生成。 */
    @PostMapping("/agents/{agentId}/sessions/{sessionId}/stop")
    public ApiResult<Map<String, Object>> stop(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 与发消息同样的三重校验：能停别人的生成任务同样是一种越权
        agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        chatStreamService.cancel(sessionId);
        return ApiResult.ok(Map.of("stopped", true));
    }

    /** 删除会话（软删除，并存清理它自己的工作目录）。 */
    @DeleteMapping("/agents/{agentId}/sessions/{sessionId}")
    public ApiResult<Void> deleteSession(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        agentChatService.deleteSession(userId, agentId, sessionId);
        return ApiResult.ok();
    }

    /**
     * 重命名会话（Agent 页侧栏的重命名）。
     *
     * <p>为什么必须在本前缀下提供：{@code PATCH /sessions/{id}} 对 Agent 会话返回 404
     * （见 {@code SessionController#requireManageableSession}），那是「管理模式不碰 Agent 会话」
     * 的边界。前端侧栏一直有这个入口却没有对应端点，于是重命名只会弹一句「重命名失败」。
     */
    @PatchMapping("/agents/{agentId}/sessions/{sessionId}")
    public ApiResult<SessionVO> renameSession(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestBody(required = false) RenameDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        AgentChatService.ChatSessionView view =
                agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        if (view.readOnly()) {
            throw new BizException(409, "该 Agent 已停止服务，不能重命名对话");
        }
        String title = dto == null || dto.title() == null ? "" : dto.title().trim();
        if (title.isEmpty()) {
            throw new BizException(400, "标题不能为空");
        }
        return ApiResult.ok(sessionService.rename(sessionId, title));
    }

    /** 重命名请求体。 */
    public record RenameDTO(String title) {}

    /**
     * 清空该会话的记录（Agent 页的「清空会话记录」）。
     *
     * <p>语义是「把这条会话的消息清掉、但保留会话本身」，与老页面的「清空消息」一致。
     * 与删除的区别：清空后还能在这条会话里继续聊，删除则连会话一起进回收站。
     */
    @DeleteMapping("/agents/{agentId}/sessions/{sessionId}/messages")
    public ApiResult<Void> clearMessages(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        sessionService.clearMessages(sessionId);
        return ApiResult.ok();
    }

    /** 发消息请求体。 */
    public record SendDTO(String content, String model) {}

    /**
     * 会话上下文占用（Agent 页输入区那条占用条）。
     *
     * <p>直接复用 {@code ContextController} 的实现，但<b>必须走这里</b>：
     * 那个控制器的归属校验只判「会话是不是你的」，不判「你是不是还能用这个 Agent」。
     * Agent 下架后仍能读到占用没有任何价值，而两个入口判定不一致时，
     * 页面就会出现「占用条还在、发消息却被 409」的错位。
     *
     * <p>与 {@code MessageController} 的做法一致：Agent 会话的读写只从本前缀进入
     * （见那边的 {@code requireManageableSession}），上下文也属于会话内容。
     */
    @GetMapping("/agents/{agentId}/sessions/{sessionId}/context")
    public ApiResult<ContextVO> context(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        // 补上「正在生成、尚未落库」的实时增量，直播时占用条才会随生成增长
        return ApiResult.ok(messageService.getContext(sessionId, chatStreamService.liveContextChars(sessionId)));
    }

    /**
     * 手动压缩上下文（Agent 页输入区的「压缩」按钮）。
     *
     * <p>压缩是<b>写操作</b>（会落一条 {@code role=summary} 消息），因此除了归属校验，
     * 还要挡只读：下架的 Agent 不允许再往会话里写东西——否则「只读」只是一句界面提示，
     * 用户仍能通过这个接口改写自己的上下文起点。
     */
    @PostMapping("/agents/{agentId}/sessions/{sessionId}/context/compress")
    public ApiResult<ContextVO> compress(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        AgentChatService.ChatSessionView view =
                agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        if (view.readOnly()) {
            throw new BizException(409, "该 Agent 已停止服务，只能查看历史对话，不能再改写上下文");
        }
        return ApiResult.ok(contextCompressService.compress(sessionId));
    }

    /**
     * 生成过程中追加补充说明（Agent 页输入区的「补充」按钮）。
     *
     * <p>语义与 {@code MessageController#supplement} 完全一致：不中断本轮，
     * 后端在下一个轮次边界把这句话注入模型上下文。
     *
     * <p>只在<b>确实有生成任务在跑</b>时才有意义，因此这里先判一次 running：
     * 否则用户会收到「已补充」而实际上什么也没发生（applied=0 的语义要靠调用方解释）。
     * 这里直接给出明确文案，前端不必再分情况。
     */
    @PostMapping("/agents/{agentId}/sessions/{sessionId}/messages/supplement")
    public ApiResult<Map<String, Object>> supplement(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestBody(required = false) SupplementDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        AgentChatService.ChatSessionView view =
                agentChatService.getSession(userId, agentId, sessionId, isAdmin(userId));
        if (view.readOnly()) {
            throw new BizException(409, "该 Agent 已停止服务，不能追加补充说明");
        }
        String content = dto == null || dto.content() == null ? "" : dto.content();
        int applied = chatStreamService.supplement(sessionId, content);
        return ApiResult.ok(Map.of("applied", applied, "running", chatStreamService.isRunning(sessionId)));
    }

    /**
     * 导入到新对话继续（Agent 页上下文接近上限时的出口）。
     *
     * <p>新会话<b>仍在同一个 Agent 下</b>，并新开一个沙箱：
     * 直接沿用源会话目录会让两条会话的产物互相覆盖（见 {@code SessionService#handoffToAgent}）。
     */
    @PostMapping("/agents/{agentId}/sessions/{sessionId}/handoff")
    public ApiResult<AgentChatService.ChatSessionView> handoff(
            @PathVariable Long agentId,
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 只读直接拦掉；requireUsable 与会话归属由 getSession 内部完成，
        // 因此这里不必再调 prepareSend（那会把同一批校验再跑一遍）。
        boolean admin = isAdmin(userId);
        AgentChatService.ChatSessionView view = agentChatService.getSession(userId, agentId, sessionId, admin);
        if (view.readOnly()) {
            throw new BizException(409, "该 Agent 已停止服务，不能发起新对话");
        }
        SessionVO created = sessionService.handoffToAgent(userId, sessionId, agentId);
        return ApiResult.ok(new AgentChatService.ChatSessionView(created, false));
    }

    /** 补充说明请求体。 */
    public record SupplementDTO(String content) {}

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** Agent 卡片：只含展示需要的字段（<b>不含 systemPrompt / allowedTools</b>）。 */
    private Map<String, Object> agentCard(Agent agent) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", agent.getId());
        card.put("name", agent.getName());
        card.put("avatar", agent.getAvatar());
        card.put("description", agent.getDescription());
        return card;
    }

    /** options 接口在极端情况下（Agent 刚被删）用的占位，避免整个页面白屏。 */
    private Agent minimalAgent(Long agentId) {
        Agent agent = new Agent();
        agent.setId(agentId);
        agent.setName("Agent");
        return agent;
    }

    /**
     * 当前用户是否管理员。
     *
     * <p>为什么不从 {@code AuthFilter} 的请求属性里取：那里只下发了 userId 与 sessionId，
     * 没有角色。加一个属性能省这次查询，但会改动全局过滤器——为了一处预览功能
     * 去动所有请求的认证路径，风险与收益不成比例。
     *
     * <p>查询失败一律按<b>非管理员</b>处理（fail-closed）：
     * 读不到身份时给管理员特权是最危险的默认值。
     */
    private boolean isAdmin(Long userId) {
        if (userId == null) {
            return false;
        }
        try {
            var user = userService.findById(userId);
            return user != null && user.isAdmin();
        } catch (Exception e) {
            return false;
        }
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

    /** 给 SSE 的三种终止路径都挂上「释放并发名额」（与 MessageController 完全一致）。 */
    private void releaseChatSlotWhenDone(SseEmitter emitter, HttpServletRequest request) {
        com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease lease =
                leaseOf(request, com.deepseek.harness.business.rate.RateLimitInterceptor.CHAT_SLOT_LEASE);
        if (lease == null) {
            return;
        }
        Runnable release = lease::releaseOnce;
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(e -> release.run());
    }

    /**
     * 从请求属性里取并发名额租约。
     *
     * <p>类型擦除后直接强转会有 unchecked 警告，因此用一个泛型方法把头收窄到具体类型。
     */
    @SuppressWarnings("unchecked")
    private static com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease leaseOf(
            HttpServletRequest request, String key) {
        Object value = request.getAttribute(key);
        return value instanceof com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease lease ? lease : null;
    }

    private static String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        String oneLine = value.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }
}
