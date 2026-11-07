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
import com.deepseek.harness.business.team.TeamAgentRunner;
import com.deepseek.harness.business.team.TeamCoordinator;
import com.deepseek.harness.business.team.TeamEventHub;
import com.deepseek.harness.business.team.TeamExportService;
import com.deepseek.harness.business.team.TeamGroupService;
import com.deepseek.harness.business.team.TeamMessageService;
import com.deepseek.harness.business.team.TeamRoles;
import com.deepseek.harness.common.ApiResult;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 团队协作（项目群聊）REST API。
 *
 * <p>接口设计围绕一个判断：<b>用户只该做两件事——提需求、在关键节点确认</b>。
 * 因此这里没有「推进到下一步」「手动触发某个角色」之类的接口：
 * 派活由核心调度器决定，用户要插手就发消息说话（自然语言），不想让某个角色参与就停用它。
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

    /**
     * 群列表。
     *
     * <p>列表里也带上 running：侧栏据此给「正在推进」的群点一个呼吸小圆点。
     * 少了它，用户只能点进群才知道调度跑到哪了——而侧栏正是他扫一眼全局的地方。
     *
     * <p>同时带上 {@code sessions}（该群各角色的隐藏会话）：侧栏要在「项目群」栏目下
     * 按群分组展示它们。放在这里而不是让前端逐群请求，是为了避免 N+1 请求——
     * 成员表本来就要按群读一遍。
     */
    @GetMapping
    public ApiResult<ItemsVO<Map<String, Object>>> list() {
        List<Map<String, Object>> items = groupService.listAll().stream()
                .map(group -> {
                    Map<String, Object> view = groupView(group);
                    view.put("running", coordinator.isRunning(group.getId()));
                    view.put("sessions", groupService.sessionViews(group.getId()));
                    return view;
                })
                .toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 角色目录：9 个角色的定义（前端「新建群」时展示团队配置）。 */
    @GetMapping("/roles")
    public ApiResult<ItemsVO<Map<String, Object>>> roles() {
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(roleView(TeamRoles.MANAGER_ROLE));
        TeamRoles.all().forEach(role -> items.add(roleView(role)));
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 新建项目群（建目录、建 9 个角色沙箱与隐藏会话）。 */
    @PostMapping
    public ApiResult<Map<String, Object>> create(@Valid @RequestBody(required = false) CreateTeamGroupDTO dto) {
        TeamGroup group = groupService.create(dto == null ? null : dto.getTitle(), dto == null ? null : dto.getGoal());
        messageService.saveSystem(
                group.getId(), "项目群已创建。团队已就位：" + TeamRoles.all().size() + " 个角色。直接说出你的需求即可，我会安排合适的人来做。");
        return ApiResult.ok(groupView(group));
    }

    /** 群详情（含成员、阶段、运行状态）。 */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        TeamGroup group = groupService.require(id);
        Map<String, Object> view = groupView(group);
        view.put("members", groupService.memberViews(id));
        view.put("running", coordinator.isRunning(id));
        view.put("stats", stats(id));
        return ApiResult.ok(view);
    }

    /** 按 uuid 查群（URL 深链用）。 */
    @GetMapping("/by-uuid/{uuid}")
    public ApiResult<Map<String, Object>> detailByUuid(@PathVariable String uuid) {
        TeamGroup group = groupService.requireByUuid(uuid);
        Map<String, Object> view = groupView(group);
        view.put("members", groupService.memberViews(group.getId()));
        view.put("running", coordinator.isRunning(group.getId()));
        view.put("stats", stats(group.getId()));
        return ApiResult.ok(view);
    }

    /** 删除群（连带清理消息、任务、产物、隐藏会话与群目录）。 */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        coordinator.stop(id);
        groupService.delete(id);
        eventHub.closeAll(id);
        return ApiResult.ok();
    }

    /** 重命名群。 */
    @PatchMapping("/{id}")
    public ApiResult<Map<String, Object>> rename(@PathVariable Long id, @RequestBody Map<String, String> body) {
        groupService.require(id);
        String title = body == null ? null : body.get("title");
        return ApiResult.ok(groupView(groupService.rename(id, title == null ? null : title.trim())));
    }

    /** 群消息列表。 */
    @GetMapping("/{id}/messages")
    public ApiResult<ItemsVO<Map<String, Object>>> messages(
            @PathVariable Long id, @RequestParam(required = false) Integer limit) {
        groupService.require(id);
        List<TeamMessage> messages =
                limit == null || limit <= 0 ? messageService.list(id) : messageService.listRecent(id, limit);
        return ApiResult.ok(
                new ItemsVO<>(messages.stream().map(messageService::toView).toList()));
    }

    /** 任务列表（前端任务面板）。 */
    @GetMapping("/{id}/tasks")
    public ApiResult<ItemsVO<Map<String, Object>>> tasks(@PathVariable Long id) {
        groupService.require(id);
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
    public ApiResult<ItemsVO<Map<String, Object>>> artifacts(@PathVariable Long id) {
        groupService.require(id);
        return ApiResult.ok(new ItemsVO<>(
                messageService.artifacts(id).stream().map(this::artifactView).toList()));
    }

    /** 读单个产物的正文（前端预览）。 */
    @GetMapping("/{id}/artifacts/{artifactId}")
    public ApiResult<Map<String, Object>> artifact(@PathVariable Long id, @PathVariable Long artifactId) {
        TeamArtifact artifact = messageService.requireArtifact(id, artifactId);
        Map<String, Object> view = artifactView(artifact);
        view.put("content", artifact.getContent());
        return ApiResult.ok(view);
    }

    /**
     * 用户在群里发言：落库并触发核心调度。
     *
     * <p>返回 204 而不是 SSE 流：调度过程通过 {@code /events} 这个长连接推送。
     * 拆成两个接口的原因——「发消息」必须立刻返回（否则浏览器会以为请求卡住），
     * 而过程推送需要一条常驻连接（用户刷新页面后还能接上）。
     *
     * <p><b>已有调度在跑时不报错</b>：项目群一轮可能跑十几分钟，此时用户想补充一句是常态。
     * 这条消息会作为「插话」处理（落库 + 注入正在干活的角色 + 排进调度队列），
     * 返回体里用 {@code mode} 区分：{@code started} 开启新一轮、{@code supplement} 插入当前轮。
     * 与单会话的 {@code /messages/supplement} 语义对齐，前端据此给出不同提示。
     */
    @PostMapping("/{id}/messages")
    public ApiResult<Map<String, Object>> send(@PathVariable Long id, @Valid @RequestBody SendTeamMessageDTO dto) {
        groupService.require(id);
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
     * 群事件流（常驻）：调度过程中的消息、成员状态、任务进度都从这里推。
     *
     * <p>与单会话的 SSE 不同，这条连接是<b>长期存在</b>的：群可能几分钟没事发生，
     * 也可能连续推十几条。前端进入群页就接上，离开就断开，断了重连会自动回放进行中的过程。
     */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable Long id, HttpServletResponse response) {
        groupService.require(id);
        // 与 MessageController 一致：显式关闭中间层缓冲，否则 nginx 会把流攒着不发
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);
        emitter.onError(e -> log.debug("项目群 {} 的事件流连接异常: {}", id, e.getMessage()));
        emitter.onCompletion(() -> log.debug("项目群 {} 的事件流连接关闭", id));
        eventHub.attach(id, emitter);
        // 连上就立即告诉前端当前状态，避免「连上了但不知道有没有在跑」的空白期
        try {
            emitter.send(SseEmitter.event().name("hello").data(Map.of("running", coordinator.isRunning(id))));
        } catch (Exception e) {
            log.debug("项目群 {} 的事件流首帧发送失败: {}", id, e.getMessage());
        }
        return emitter;
    }

    /** 当前是否有调度在跑（前端刷新后用于判断是否要接续显示「进行中」）。 */
    @GetMapping("/{id}/status")
    public ApiResult<Map<String, Object>> status(@PathVariable Long id) {
        groupService.require(id);
        return ApiResult.ok(Map.of("running", coordinator.isRunning(id)));
    }

    /** 停止当前调度。 */
    @PostMapping("/{id}/stop")
    public ApiResult<Map<String, Object>> stop(@PathVariable Long id) {
        groupService.require(id);
        boolean stopped = coordinator.stop(id);
        return ApiResult.ok(Map.of("stopped", stopped));
    }

    /** 调整成员（权限 / 模型 / 是否启用）。 */
    @PatchMapping("/{id}/members/{roleKey}")
    public ApiResult<Map<String, Object>> updateMember(
            @PathVariable Long id, @PathVariable String roleKey, @Valid @RequestBody UpdateTeamMemberDTO dto) {
        groupService.require(id);
        TeamMember member =
                groupService.updateMember(id, roleKey, dto.getPermission(), dto.getModel(), dto.getEnabled());
        return ApiResult.ok(memberView(member));
    }

    /** 封存群（只读）：封存后不再接受新消息触发调度，但记录仍可查阅。 */
    @PostMapping("/{id}/archive")
    public ApiResult<Map<String, Object>> archive(@PathVariable Long id) {
        coordinator.stop(id);
        TeamGroup group = groupService.archive(id);
        messageService.saveSystem(id, "该项目群已封存，转为只读。可随时导出记录归档。");
        return ApiResult.ok(groupView(group));
    }

    /** 解封群。 */
    @PostMapping("/{id}/unarchive")
    public ApiResult<Map<String, Object>> unarchive(@PathVariable Long id) {
        TeamGroup group = groupService.unarchive(id);
        messageService.saveSystem(id, "该项目群已解封，可以继续推进。");
        return ApiResult.ok(groupView(group));
    }

    /**
     * 导出群记录（zip：聊记录、任务、产物清单、共享区文件实体）。
     *
     * <p>导出的是「给人看的归档」：markdown 为主，附一份机器可读的 JSON。
     * 用户封存项目后拿这份 zip 就能离线查阅，不必再进系统。
     */
    @GetMapping("/{id}/export")
    public void export(@PathVariable Long id, HttpServletResponse response) throws IOException {
        TeamGroup group = groupService.require(id);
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

    /** 成员打开其沙箱的文件（前端「查看它的工作目录」入口用）。 */
    @GetMapping("/{id}/members/{roleKey}/sandbox")
    public ApiResult<Map<String, Object>> sandbox(@PathVariable Long id, @PathVariable String roleKey) {
        TeamMember member = groupService.requireMember(id, roleKey);
        Map<String, Object> view = memberView(member);
        view.put("files", listSandbox(member));
        return ApiResult.ok(view);
    }

    /** 列出沙箱顶层文件（最多 200 条；不做递归，避免大目录拖垮接口）。 */
    private List<Map<String, Object>> listSandbox(TeamMember member) {
        List<Map<String, Object>> files = new ArrayList<>();
        String path = member.getSandboxPath();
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
            log.debug("列出沙箱 {} 失败: {}", path, e.getMessage());
        }
        return files;
    }

    /** 群视图。 */
    private Map<String, Object> groupView(TeamGroup group) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", group.getId());
        view.put("uuid", group.getUuid());
        view.put("title", group.getTitle());
        view.put("goal", group.getGoal());
        view.put("stage", group.getCurrentStage());
        view.put("stageLabel", TeamMessageService.stageLabel(group.getCurrentStage()));
        view.put("status", group.getStatus());
        view.put("rootPath", group.getRootPath());
        view.put("createdAt", group.getCreatedAt());
        view.put("updatedAt", group.getUpdatedAt());
        view.put("roleCount", TeamRoles.all().size() + 1);
        return view;
    }

    /** 角色定义视图。 */
    private Map<String, Object> roleView(TeamRoles.Role role) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("roleKey", role.roleKey());
        view.put("displayName", role.displayName());
        view.put("emoji", role.emoji());
        view.put("stage", role.stage());
        view.put("stageLabel", TeamMessageService.stageLabel(role.stage()));
        view.put("duty", role.duty());
        view.put("defaultPermission", role.defaultPermission());
        view.put("isManager", role.isManager());
        view.put("canWrite", TeamRoles.canWrite(role.roleKey()));
        return view;
    }

    /** 成员视图。 */
    private Map<String, Object> memberView(TeamMember member) {
        TeamRoles.Role role = TeamRoles.find(member.getRoleKey()).orElse(null);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", member.getId());
        view.put("roleKey", member.getRoleKey());
        view.put("displayName", member.getDisplayName());
        view.put("status", member.getStatus());
        view.put("enabled", member.available());
        view.put("permission", member.getPermission());
        view.put("model", member.getModel());
        view.put("sandboxPath", member.getSandboxPath());
        view.put("emoji", role == null ? "" : role.emoji());
        view.put("duty", role == null ? "" : role.duty());
        view.put("stage", role == null ? null : role.stage());
        view.put("isManager", role != null && role.isManager());
        view.put("canWrite", role != null && TeamRoles.canWrite(role.roleKey()));
        return view;
    }

    /** 产物视图。 */
    private Map<String, Object> artifactView(TeamArtifact artifact) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", artifact.getId());
        view.put("taskId", artifact.getTaskId());
        view.put("roleKey", artifact.getRoleKey());
        view.put("roleName", messageService.roleDisplayName(artifact.getRoleKey()));
        view.put("name", artifact.getName());
        view.put("path", artifact.getPath());
        view.put("sharedPath", artifact.getSharedPath());
        view.put("size", artifact.getSizeBytes());
        // 正文随清单一起下发：前端点开预览时不必再发一次请求。
        // 长文本在入库时已按上限截断（见 TeamMessageService.readTextIfSmall），不会撑爆响应体。
        view.put("content", artifact.getContent());
        view.put("createdAt", artifact.getCreatedAt());
        return view;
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
            log.debug("统计项目群 {} 失败: {}", groupId, e.getMessage());
        }
        return stats;
    }

    /** 文件名按 RFC 5987 编码（中文文件名不编码会在部分浏览器变成乱码或直接失败）。 */
    private String encodeFileName(String name) {
        return java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
