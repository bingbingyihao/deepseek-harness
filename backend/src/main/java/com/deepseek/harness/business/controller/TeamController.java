package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.dto.CreateTeamGroupDTO;
import com.deepseek.harness.business.pojo.dto.SendTeamMessageDTO;
import com.deepseek.harness.business.pojo.dto.UpdateTeamMemberDTO;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.PageVO;
import com.deepseek.harness.business.team.TeamAgentRunner;
import com.deepseek.harness.business.team.TeamCoordinator;
import com.deepseek.harness.business.team.TeamEventHub;
import com.deepseek.harness.business.team.TeamExportService;
import com.deepseek.harness.business.team.TeamGroupService;
import com.deepseek.harness.business.team.TeamMessageService;
import com.deepseek.harness.business.team.TeamPlanCodec;
import com.deepseek.harness.business.team.TeamRoles;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 团队协作（群聊）REST API。
 *
 * <p>接口设计围绕一个判断：<b>用户只该做两件事——提需求、在关键节点确认</b>。
 * 因此这里没有「推进到下一步」「手动触发某个成员」之类的接口：
 * 派活由组长自己决定，用户要插手就发消息说话（自然语言），不想让某个成员参与就停用它。
 */
@RestController
@RequestMapping("/api/v1/teams")
@RequiredArgsConstructor
@Slf4j
public class TeamController {

    /** 事件中心的 SSE 连接超时（毫秒）：0 表示不超时，由客户端断开或服务关闭结束。 */
    private static final long SSE_TIMEOUT = 0L;

    private final TeamGroupService groupService;
    private final TeamMessageService messageService;
    private final TeamCoordinator coordinator;
    private final TeamAgentRunner agentRunner;
    private final TeamEventHub eventHub;
    private final TeamExportService exportService;
    private final TeamTaskMapper taskMapper;
    /** SSE 连接名额的释放（占用在 RateLimitInterceptor，释放在这里——只有这里拿得到 emitter）。 */
    private final com.deepseek.harness.business.rate.ChatConcurrencyGuard chatConcurrencyGuard;

    /**
     * 群列表。
     *
     * <p>列表里也带上 running：侧栏据此给「正在推进」的群点一个呼吸小圆点。
     * 少了它，用户只能点进群才知道跑到哪了——而侧栏正是他扫一眼全局的地方。
     *
     * <p>同时带上 {@code sessions}（该群各成员的隐藏会话）：侧栏要在「群」栏目下
     * 按群分组展示它们。放在这里而不是让前端逐群请求，是为了避免 N+1 请求。
     */
    @GetMapping
    public ApiResult<ItemsVO<Map<String, Object>>> list(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<Map<String, Object>> items = groupService.listAll(userId).stream()
                .map(group -> {
                    Map<String, Object> view = groupView(group);
                    view.put("running", coordinator.isRunning(group.getId()));
                    view.put("sessions", groupService.sessionViews(group.getId()));
                    // 计划随列表一起下发：侧栏那条副标题要显示「第几步 / 共几步」，
                    // 少了它侧栏只剩一个静态标题，用户扫一眼看不出这个群推进到哪了。
                    view.put("plan", TeamPlanCodec.view(groupService.planOf(group)));
                    return view;
                })
                .toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 角色模板目录（新建群时给用户一个「这个组大概会有谁」的参考，不是固定成员）。 */
    @GetMapping("/roles")
    public ApiResult<ItemsVO<Map<String, Object>>> roles() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(roleView(TeamRoles.MANAGER_ROLE));
        TeamRoles.TEMPLATES.forEach(role -> items.add(roleView(role)));
        return ApiResult.ok(new ItemsVO<>(items));
    }

    @PostMapping
    public ApiResult<Map<String, Object>> create(
            @Valid @RequestBody(required = false) CreateTeamGroupDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 群的归属人：角色会话会记在这个人名下。群本身暂不做按人隔离
        // （与「本次只针对会话列表/详情/回收站做区分」的范围一致），
        // 但会话归属必须一致，否则角色会话以后会变成无主数据。
        TeamGroup group =
                groupService.create(userId, dto == null ? null : dto.getTitle(), dto == null ? null : dto.getGoal());
        messageService.saveSystem(group.getId(), "群已建好，组长已就位。直接说你想做什么就行，他会安排。");
        return ApiResult.ok(groupView(group));
    }

    /** 群详情（含成员、计划、运行状态）。 */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(detailView(groupService.require(userId, id)));
    }

    /** 按 uuid 查群（URL 深链用）。 */
    @GetMapping("/by-uuid/{uuid}")
    public ApiResult<Map<String, Object>> detailByUuid(
            @PathVariable String uuid,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(detailView(groupService.requireByUuid(userId, uuid)));
    }

    /**
     * 删除群：<b>软删除</b>，移入「最近删除」，可恢复。
     *
     * <p>真正清理数据的是 {@code DELETE /{id}/purge}，只有用户明确点「彻底删除」才会走到。
     *
     * <p>删除时要停掉正在跑的调度、断开该群的事件流：群已不可访问，
     * 后台还在跑只会往一个用户看不见的地方写数据，白烧 token。
     * 但<b>不断开也不清数据</b>——恢复后连接会由前端重新建立。
     */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        coordinator.stop(id);
        groupService.delete(id);
        eventHub.closeAll(id);
        return ApiResult.ok();
    }

    /**
     * 「最近删除」的群列表。
     *
     * <p>群作为<b>一条记录</b>出现在回收站，而不是把它下面那 9~10 个角色会话逐条列出：
     * 角色会话是群的内部组成部分，生命周期跟随群；逐条展示既认不出属于哪个群，
     * 单独恢复也只会得到指向已清理目录的空壳会话。
     */
    @GetMapping("/deleted")
    public ApiResult<ItemsVO<Map<String, Object>>> listDeleted(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<Map<String, Object>> items =
                groupService.listDeleted(userId).stream().map(this::groupView).toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 从「最近删除」恢复一个群（连同成员、消息、任务、产物一起回来）。 */
    @PostMapping("/{id}/restore")
    public ApiResult<Map<String, Object>> restore(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 恢复的对象是已软删除的群，require 会把「已删除」当成不存在，
        // 因此这里用 requireIncludingDeleted 做归属校验，再交给 restore 执行。
        groupService.requireIncludingDeleted(userId, id);
        return ApiResult.ok(groupView(groupService.restore(id)));
    }

    /**
     * 彻底删除群（不可恢复）：物理清除群、成员、消息、任务、产物、角色会话与工作目录。
     *
     * <p>用独立的 {@code /purge} 而不是给 DELETE 加参数：这是两件危险程度完全不同的事，
     * 让它们在 URL 上就分开，读代码与读访问日志时都不会混淆。
     */
    @DeleteMapping("/{id}/purge")
    public ApiResult<Void> purge(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 同上：purge 的对象是已软删除的群
        groupService.requireIncludingDeleted(userId, id);
        groupService.purge(id);
        eventHub.closeAll(id);
        return ApiResult.ok();
    }

    /** 重命名群。 */
    @PatchMapping("/{id}")
    public ApiResult<Map<String, Object>> rename(
            @PathVariable Long id,
            @RequestBody Map<String, String> body,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        String title = body == null ? null : body.get("title");
        return ApiResult.ok(groupView(groupService.rename(id, title == null ? null : title.trim())));
    }

    /** 群消息列表。 */
    @GetMapping("/{id}/messages")
    public ApiResult<ItemsVO<Map<String, Object>>> messages(
            @PathVariable Long id,
            @RequestParam(required = false) Integer limit,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        List<TeamMessage> messages =
                limit == null || limit <= 0 ? messageService.list(id) : messageService.listRecent(id, limit);
        return ApiResult.ok(
                new ItemsVO<>(messages.stream().map(messageService::toView).toList()));
    }

    /**
     * 分页读取群消息（游标分页，从最新往更早翻）。
     *
     * <p>长群里一次拉全量会明显卡顿；前端首屏走这个接口，往上游时用 nextBefore 取更早的。
     * 保留上面的全量接口：导出与「封存后归档」等场景仍需要完整记录。
     */
    @GetMapping("/{id}/messages/page")
    public ApiResult<PageVO<Map<String, Object>>> messagesPage(
            @PathVariable Long id,
            @RequestParam(required = false) Long before,
            @RequestParam(required = false, defaultValue = "50") int limit,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        return ApiResult.ok(messageService.pageByGroup(id, before, limit));
    }

    /** 当前计划（前端计划卡刷新用；群详情里也带一份，这里给独立轮询/局部刷新留个口）。 */
    @GetMapping("/{id}/plan")
    public ApiResult<Map<String, Object>> plan(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        TeamGroup group = groupService.require(userId, id);
        return ApiResult.ok(TeamPlanCodec.view(groupService.planOf(group)));
    }

    /** 任务列表（前端「正在做的事」面板）。 */
    @GetMapping("/{id}/tasks")
    public ApiResult<ItemsVO<Map<String, Object>>> tasks(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        List<TeamTask> tasks =
                taskMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TeamTask>()
                        .eq(TeamTask::getGroupId, id)
                        .orderByDesc(TeamTask::getId)
                        .last("LIMIT 200"));
        return ApiResult.ok(
                new ItemsVO<>(tasks.stream().map(agentRunner::taskView).toList()));
    }

    /** 产物列表。 */
    @GetMapping("/{id}/artifacts")
    public ApiResult<ItemsVO<Map<String, Object>>> artifacts(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        return ApiResult.ok(new ItemsVO<>(
                messageService.artifacts(id).stream().map(this::artifactView).toList()));
    }

    /**
     * 读单个产物的正文（前端预览）。
     *
     * <p><b>归属校验不能只靠 {@code messageService.requireArtifact}</b>：那个方法只校验
     * 「该产物属于这个群」，不校验「这个群属于你」。少了 {@code groupService.require}
     * 这一句，任何登录用户拿到 (群id, 产物id) 就能读别人群里的产物正文。
     */
    @GetMapping("/{id}/artifacts/{artifactId}")
    public ApiResult<Map<String, Object>> artifact(
            @PathVariable Long id,
            @PathVariable Long artifactId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        TeamArtifact artifact = messageService.requireArtifact(id, artifactId);
        Map<String, Object> view = artifactView(artifact);
        view.put("content", artifact.getContent());
        return ApiResult.ok(view);
    }

    /**
     * 下载单个产物文件（二进制也能下，比如 xlsx / zip / 图片）。
     *
     * <p>此前只有「导出整个群 zip」这一个出口，用户想单独拿一份做好的表格，
     * 只能先导出全部再自己挑——而产物面板本来就列着每个文件，点它就该能拿走。
     *
     * <p>路径来自 {@code team_artifact.path}（登记时已限定在群工作目录内），
     * 但这里仍按「解析后必须仍在群目录内」再校验一次：登记逻辑将来若被改坏，
     * 这一层能把路径穿越挡在文件系统之前。
     *
     * <p><b>方法上的 {@code @GetMapping} 不能漏</b>：此前这个方法体是完整的，
     * 却没有映射注解，于是它根本没有被注册成路由——前端
     * （{@code frontend/src/api/index.js#artifactDownloadUrl}）与
     * {@link AuthFilter#allowsTokenInQuery} 的 {@code /download} 后缀白名单
     * 都在按 {@code /teams/{id}/artifacts/{aid}/download} 调它，实际必然 404。
     *
     * <p>这是浏览器直发的顶层导航（下载），带不上 {@code X-Auth-Token} 请求头，
     * 因此走 {@code access_token} 查询参数：该路径以 {@code /download} 结尾，
     * 命中 {@code TOKEN_IN_QUERY_SUFFIX}，且只接受 {@code GET}。
     */
    @GetMapping("/{id}/artifacts/{artifactId}/download")
    public void downloadArtifact(
            @PathVariable Long id,
            @PathVariable Long artifactId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            jakarta.servlet.http.HttpServletResponse response)
            throws IOException {
        TeamGroup group = groupService.require(userId, id);
        TeamArtifact artifact = messageService.requireArtifact(id, artifactId);
        String root = group.getRootPath();
        if (root == null || root.isBlank()) {
            throw new com.deepseek.harness.common.BizException(400, "这个群没有工作目录，无法下载产物");
        }
        java.nio.file.Path base = java.nio.file.Path.of(root).toAbsolutePath().normalize();
        java.nio.file.Path file = base.resolve(artifact.getPath()).normalize();
        if (!file.startsWith(base)) {
            throw new com.deepseek.harness.common.BizException(400, "产物路径越界，已拒绝下载");
        }
        if (!java.nio.file.Files.isRegularFile(file)) {
            throw new com.deepseek.harness.common.BizException(404, "产物文件不存在（可能已被移动或删除）");
        }
        String name = artifact.getName() == null || artifact.getName().isBlank()
                ? file.getFileName().toString()
                : artifact.getName();
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setContentLengthLong(java.nio.file.Files.size(file));
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFileName(name));
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(file)) {
            in.transferTo(response.getOutputStream());
            response.flushBuffer();
        }
    }

    /**
     * 用户在群里发言：落库并触发组长调度。
     *
     * <p>返回 204 而不是 SSE 流：调度过程通过 {@code /events} 这个长连接推送。
     * 拆成两个接口的原因——「发消息」必须立刻返回（否则浏览器会以为请求卡住），
     * 而过程推送需要一条常驻连接（用户刷新页面后还能接上）。
     *
     * <p><b>已有调度在跑时不报错</b>：一轮可能跑十几分钟，此时用户想补充一句是常态。
     * 这条消息会作为「插话」处理（落库 + 注入正在干活的成员 + 排进调度队列），
     * 返回体里用 {@code mode} 区分：{@code started} 开启新一轮、{@code supplement} 插入当前轮。
     */
    @PostMapping("/{id}/messages")
    public ApiResult<Map<String, Object>> send(
            @PathVariable Long id,
            @Valid @RequestBody SendTeamMessageDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        String mode = coordinator.submit(id, dto.getContent(), (name, data) -> eventHub.publish(id, name, data));
        boolean supplement = TeamCoordinator.MODE_SUPPLEMENT.equals(mode);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", true);
        result.put("running", true);
        result.put("mode", mode);
        result.put("supplement", supplement);
        return ApiResult.ok(result);
    }

    /**
     * 群事件流（常驻）：调度过程中的消息、成员状态、计划、任务进度都从这里推。
     *
     * <p>与单会话的 SSE 不同，这条连接是<b>长期存在</b>的：群可能几分钟没事发生，
     * 也可能连续推十几条。前端进入群页就接上，离开就断开，断了重连会自动回放进行中的过程
     * （回放由 {@code TeamEventHub#attach} 负责，只回放「本轮已发生的事」，不是全部历史）。
     *
     * <p><b>这个方法曾被整块注释掉，导致前端 {@code GET /teams/{id}/events} 必然 500</b>：
     * 路由不存在时 Spring 会把它当成静态资源去解析，抛
     * {@code NoResourceFoundException: No static resource api/v1/teams/{id}/events}。
     * 表现是进群页就报 500、群内消息与成员状态完全不动，而侧栏的全局流
     * （{@code /events/all}）却是好的——极易被误判成「后端没起来」。
     *
     * <p>恢复时注意两点，缺一个就会出问题：
     * <ol>
     *   <li>必须 {@code groupService.require(userId, id)}：事件流会推送群内全部过程，
     *       不校验归属等于让人订阅别人的群；</li>
     *   <li>连接名额的释放要接在 emitter 的三条终止路径上（见
     *       {@link #releaseSseSlotWhenDone}），否则用户关几次页面就再也开不了流。</li>
     * </ol>
     */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(
            @PathVariable Long id,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            jakarta.servlet.http.HttpServletRequest request,
            HttpServletResponse response) {
        groupService.require(userId, id);
        // 与 MessageController 一致：显式关闭中间层缓冲，否则 nginx 会把流攒着不发
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);
        // 连接名额由 RateLimitInterceptor 占用，三条终止路径都要释放。
        // 必须先 markHandedOver 再注册回调，否则 afterCompletion 会在异步刚开启时
        // 就把名额还回去（长连接还在跑，等于放宽了限额）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.markHandedOver(request);
        releaseSseSlotWhenDone(emitter, request);
        // 确认交接：回调已经挂上，释放责任正式转移给它们。
        // 若某条路径没走到这一步，afterCompletion 会兜底释放（见 RateLimitInterceptor）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.confirmHandedOver(request);
        emitter.onError(e -> {
            eventHub.detach(id, emitter);
            log.debug("群 {} 的事件流连接异常: {}", id, e.getMessage());
        });
        emitter.onCompletion(() -> {
            eventHub.detach(id, emitter);
            log.debug("群 {} 的事件流连接关闭", id);
        });
        emitter.onTimeout(() -> eventHub.detach(id, emitter));
        // attach 内部会先把「本轮已发生的调度过程」回放给它，再接上实时推送
        eventHub.attach(id, emitter);
        // 连上就立即告诉前端当前状态，避免「连上了但不知道有没有在跑」的空白期
        try {
            emitter.send(SseEmitter.event().name("hello").data(Map.of("running", coordinator.isRunning(id))));
        } catch (Exception e) {
            log.debug("群 {} 的事件流首帧发送失败: {}", id, e.getMessage());
        }
        return emitter;
    }

    /**
     * 给 SSE 连接的三条终止路径都挂上「释放连接名额」。
     *
     * <p>只挂 {@code onCompletion} 会漏掉「浏览器直接关页面」（走 {@code onError}）
     * 与「服务端超时」（走 {@code onTimeout}），泄漏的名额会让用户再也开不了新的事件流。
     *
     * <p>释放走 {@code Lease#releaseOnce()}：三条回调可能同时触发，拦截器的
     * {@code afterCompletion} 也会兜一次，因此必须幂等——重复 DECR 会让计数变负，
     * 用户反而获得超额名额。
     */
    private void releaseSseSlotWhenDone(SseEmitter emitter, jakarta.servlet.http.HttpServletRequest request) {
        Object attr = request == null
                ? null
                : request.getAttribute(com.deepseek.harness.business.rate.RateLimitInterceptor.SSE_SLOT_LEASE);
        if (!(attr instanceof com.deepseek.harness.business.rate.ChatConcurrencyGuard.Lease lease)) {
            // 没有占用名额（限流关闭或非 REQUEST 派发）：不注册回调，避免空转
            return;
        }
        Runnable release = lease::releaseOnce;
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(e -> release.run());
    }

    /** 当前是否有调度在跑（前端刷新后用于判断是否要接续显示「进行中」）。 */
    @GetMapping("/{id}/status")
    public ApiResult<Map<String, Object>> status(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        return ApiResult.ok(Map.of("running", coordinator.isRunning(id)));
    }

    /**
     * 全局群事件流（常驻）：一次覆盖<b>所有群</b>的进度变化。
     *
     * <p>为什么在「单群事件流」之外再加一条：{@code /{id}/events} 只服务用户当前打开的那个群，
     * 切走就断。而侧栏要在同一屏里展示所有群的进度，用户同一时刻只可能打开一个群——
     * 其余群的进度因此无人接收，表现为「只有当前展示的群才会实时更新」。
     *
     * <p>每条事件载荷形如 {@code { groupId, name, data }}：前端按 groupId 落到侧栏对应那一行。
     * 不做回放：连上后前端先自己拉一次群列表拿全量状态，之后靠这里的增量维持实时。
     *
     * <p>路径选 {@code /events/all} 而不是 {@code /{id}/...}：后者会被 {@code /{id}/events}
     * 当成「id = events」的路由竞争，语义上也不属于某一个群。
     */
    @GetMapping(value = "/events/all", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter eventsAll(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            jakarta.servlet.http.HttpServletRequest request,
            HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);
        // 连接名额由 RateLimitInterceptor 占用，这里转交给 emitter 的三条终止路径。
        // 先 markHandedOver 再注册回调：否则 afterCompletion 会在异步刚开启时
        // 就提前归还名额（长连接还在跑，等于放宽了限额）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.markHandedOver(request);
        releaseSseSlotWhenDone(emitter, request);
        // 确认交接：回调已经挂上，释放责任正式转移给它们。
        // 若某条路径没走到这一步，afterCompletion 会兜底释放（见 RateLimitInterceptor）。
        com.deepseek.harness.business.rate.RateLimitInterceptor.confirmHandedOver(request);
        emitter.onCompletion(() -> {
            eventHub.detachGlobal(emitter);
            log.debug("全局群事件流连接关闭");
        });
        emitter.onTimeout(() -> eventHub.detachGlobal(emitter));
        emitter.onError(e -> {
            eventHub.detachGlobal(emitter);
            log.debug("全局群事件流连接异常: {}", e.getMessage());
        });
        eventHub.attachGlobal(emitter, userId);
        try {
            emitter.send(SseEmitter.event().name("hello").data(Map.of("ok", true)));
        } catch (Exception e) {
            log.debug("全局群事件流首帧发送失败: {}", e.getMessage());
        }
        return emitter;
    }

    /** 停止当前调度。 */
    @PostMapping("/{id}/stop")
    public ApiResult<Map<String, Object>> stop(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        boolean stopped = coordinator.stop(id);
        return ApiResult.ok(Map.of("stopped", stopped));
    }

    /** 调整成员（模型 / 是否启用）。 */
    @PatchMapping("/{id}/members/{roleKey}")
    public ApiResult<Map<String, Object>> updateMember(
            @PathVariable Long id,
            @PathVariable String roleKey,
            @Valid @RequestBody UpdateTeamMemberDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        TeamMember member = groupService.updateMember(id, roleKey, dto.getModel(), dto.getEnabled());
        return ApiResult.ok(memberView(member));
    }

    /** 移除一个帮手（组长点错了人、或用户不想让他参与时）。 */
    @DeleteMapping("/{id}/members/{roleKey}")
    public ApiResult<Void> removeMember(
            @PathVariable Long id,
            @PathVariable String roleKey,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        groupService.removeMember(id, roleKey);
        return ApiResult.ok();
    }

    /**
     * 封存群（只读）：封存后不再接受新消息触发调度，但记录仍可查阅。
     *
     * <p>归属校验必须在 {@code coordinator.stop} 之前：否则任何登录用户都能顺手
     * 停掉别人正在跑的调度，再把群封存掉。
     */
    @PostMapping("/{id}/archive")
    public ApiResult<Map<String, Object>> archive(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        coordinator.stop(id);
        TeamGroup group = groupService.archive(id);
        messageService.saveSystem(id, "这个群已封存，转为只读。可随时导出记录归档。");
        return ApiResult.ok(groupView(group));
    }

    /** 解封群（只能解封自己的）。 */
    @PostMapping("/{id}/unarchive")
    public ApiResult<Map<String, Object>> unarchive(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        groupService.require(userId, id);
        TeamGroup group = groupService.unarchive(id);
        messageService.saveSystem(id, "群已解封，可以继续往下做。");
        return ApiResult.ok(groupView(group));
    }

    /**
     * 导出群记录（zip：聊记录、任务、产物清单、工作目录里的文件实体）。
     *
     * <p>导出的是「给人看的归档」：markdown 为主，附一份机器可读的 JSON。
     * 用户封存任务后拿这份 zip 就能离线查阅，不必再进系统。
     */
    @GetMapping("/{id}/export")
    public void export(
            @PathVariable Long id,
            HttpServletResponse response,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId)
            throws IOException {
        TeamGroup group = groupService.require(userId, id);
        List<TeamMember> members = groupService.members(id);
        List<TeamMessage> messages = messageService.list(id);
        List<TeamTask> tasks =
                taskMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TeamTask>()
                        .eq(TeamTask::getGroupId, id)
                        .orderByAsc(TeamTask::getId));
        List<TeamArtifact> artifacts = messageService.artifacts(id);

        String fileName = "team-"
                + (group.getTitle() == null || group.getTitle().isBlank()
                        ? group.getUuid()
                        : group.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_"))
                + ".zip";
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encodeFileName(fileName));
        exportService.export(group, members, messages, tasks, artifacts, response.getOutputStream());
        response.flushBuffer();
    }

    /**
     * 列出群工作目录里的文件（前端「看看他们的工作目录」入口用）。
     *
     * <p>不再按成员分沙箱：全群一个目录，所以这里只需要群 id。
     */
    @GetMapping("/{id}/files")
    public ApiResult<Map<String, Object>> files(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        TeamGroup group = groupService.require(userId, id);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("rootPath", group.getRootPath());
        view.put("files", listGroupFiles(group));
        return ApiResult.ok(view);
    }

    /** 列出工作目录顶层文件（最多 200 条；不做递归，避免大目录拖垮接口）。 */
    private List<Map<String, Object>> listGroupFiles(TeamGroup group) {
        List<Map<String, Object>> files = new ArrayList<>();
        String path = group.getRootPath();
        if (path == null || path.isBlank()) {
            return files;
        }
        try (java.util.stream.Stream<java.nio.file.Path> stream =
                java.nio.file.Files.list(java.nio.file.Path.of(path))) {
            stream.sorted().limit(200).forEach(file -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", file.getFileName().toString());
                item.put("dir", java.nio.file.Files.isDirectory(file));
                try {
                    item.put("size", java.nio.file.Files.size(file));
                } catch (IOException e) {
                    item.put("size", 0L);
                }
                files.add(item);
            });
        } catch (IOException e) {
            log.debug("列出群 {} 的工作目录 {} 失败: {}", group.getId(), path, e.getMessage());
        }
        return files;
    }

    /** 群详情视图（列表/详情/深链共用一套字段）。 */
    private Map<String, Object> detailView(TeamGroup group) {
        Map<String, Object> view = groupView(group);
        view.put("members", groupService.memberViews(group.getId()));
        view.put("running", coordinator.isRunning(group.getId()));
        view.put("plan", TeamPlanCodec.view(groupService.planOf(group)));
        view.put("stats", stats(group.getId()));
        return view;
    }

    /** 群视图。回收站也用它，因此带上 deletedAt 与 deleted 标记。 */
    private Map<String, Object> groupView(TeamGroup group) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", group.getId());
        view.put("uuid", group.getUuid());
        view.put("title", group.getTitle());
        view.put("goal", group.getGoal());
        view.put("status", group.getStatus());
        view.put("rootPath", group.getRootPath());
        view.put("planUpdatedAt", group.getPlanUpdatedAt());
        view.put("createdAt", group.getCreatedAt());
        view.put("updatedAt", group.getUpdatedAt());
        // 回收站需要：删除时间、是否已删除、以及「这条是群不是会话」的显式标记。
        // 前端把群与会话放在同一个「最近删除」列表里渲染，靠 kind 区分点击行为
        // （群点进去是 /team/{uuid}，会话点进去是 /chat/{uuid}）。
        view.put("deletedAt", group.getDeletedAt());
        view.put("deleted", group.getDeletedAt() != null);
        view.put("kind", "team");
        return view;
    }

    /** 角色模板视图。 */
    private Map<String, Object> roleView(TeamRoles.Role role) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("roleKey", role.roleKey());
        view.put("displayName", role.displayName());
        view.put("emoji", role.emoji());
        view.put("duty", role.duty());
        view.put("isManager", role.isManager());
        return view;
    }

    /** 成员视图。 */
    private Map<String, Object> memberView(TeamMember member) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", member.getId());
        view.put("roleKey", member.getRoleKey());
        view.put("roleKind", member.getRoleKind());
        view.put("displayName", member.getDisplayName());
        view.put("status", member.getStatus());
        view.put("enabled", member.available());
        view.put("model", member.getModel());
        view.put("emoji", member.getEmoji() == null ? "" : member.getEmoji());
        view.put("duty", member.getDuty() == null ? "" : member.getDuty());
        view.put("isManager", member.isManager());
        return view;
    }

    /** 产物视图。 */
    private Map<String, Object> artifactView(TeamArtifact artifact) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", artifact.getId());
        view.put("taskId", artifact.getTaskId());
        view.put("roleKey", artifact.getRoleKey());
        view.put("roleName", memberNameOf(artifact.getGroupId(), artifact.getRoleKey()));
        view.put("name", artifact.getName());
        view.put("path", artifact.getPath());
        view.put("size", artifact.getSizeBytes());
        // 正文随清单一起下发：前端点开预览时不必再发一次请求。
        // 长文本在入库时已按上限截断（见 TeamMessageService.readTextIfSmall），不会撑爆响应体。
        view.put("content", artifact.getContent());
        view.put("createdAt", artifact.getCreatedAt());
        return view;
    }

    /** 成员展示名（名字存在成员表里，查不到时退回 key，不让展示名拖垮整个列表接口）。 */
    private String memberNameOf(Long groupId, String roleKey) {
        if (groupId == null || roleKey == null || roleKey.isBlank()) {
            return "";
        }
        if (TeamRoles.MANAGER.equals(roleKey)) {
            return TeamRoles.MANAGER_ROLE.displayName();
        }
        try {
            return groupService.requireMember(groupId, roleKey).getDisplayName();
        } catch (Exception e) {
            return roleKey;
        }
    }

    /** 统计（前端头部展示）。 */
    private Map<String, Object> stats(Long groupId) {
        Map<String, Object> stats = new LinkedHashMap<>();
        try {
            stats.put("messages", messageService.list(groupId).size());
            stats.put(
                    "tasks",
                    taskMapper.selectCount(
                            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<TeamTask>()
                                    .eq(TeamTask::getGroupId, groupId)));
            stats.put("artifacts", messageService.artifacts(groupId).size());
        } catch (Exception e) {
            log.debug("统计群 {} 失败: {}", groupId, e.getMessage());
        }
        return stats;
    }

    /** 文件名按 RFC 5987 编码（中文文件名不编码会在部分浏览器变成乱码或直接失败）。 */
    private String encodeFileName(String name) {
        return java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
