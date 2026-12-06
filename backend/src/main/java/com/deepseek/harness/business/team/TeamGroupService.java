package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.SshAuditLogMapper;
import com.deepseek.harness.business.dao.TeamArtifactMapper;
import com.deepseek.harness.business.dao.TeamGroupMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.TeamMessageMapper;
import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.SshAuditLog;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.service.Ownership;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 群的建立、成员管理与计划维护。
 *
 * <p>建群只做两件事：建一个共享工作目录、建<b>组长一个人</b>。
 * 帮手不再预先创建——由组长在第一次规划时按任务自己点人（见 {@link #addMember}）。
 * 早期实现建群即拉满 8 个开发角色，于是写论文的群里有「部署师」、做行程的群里有「测试师」。
 *
 * <p>每个成员都持有一个隐藏会话（复用既有的模型调用与工具执行链路），
 * 但工作区全部指向<b>群目录</b>：全群一张桌子，谁写的文件别人都看得见。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamGroupService {

    /** 群状态。 */
    public static final String STATUS_ACTIVE = "active";

    public static final String STATUS_ARCHIVED = "archived";

    /** 成员运行状态。 */
    public static final String MEMBER_IDLE = "idle";

    public static final String MEMBER_WORKING = "working";

    public static final String MEMBER_ERROR = "error";

    private final TeamGroupMapper groupMapper;
    private final TeamMemberMapper memberMapper;
    private final TeamMessageMapper messageMapper;
    private final TeamTaskMapper taskMapper;
    private final TeamArtifactMapper artifactMapper;
    private final SessionMapper sessionMapper;
    private final SshAuditLogMapper sshAuditLogMapper;
    private final WorkspaceService workspaceService;
    private final SessionService sessionService;
    private final TeamWorkspaceService teamWorkspaceService;
    private final ObjectMapper objectMapper;

    /** 群列表（按更新时间倒序）。 */
    /**
     * 我的群列表。
     *
     * <p>{@code userId == null} 表示内部链路（不过滤），例如状态恢复。
     */
    public List<TeamGroup> listAll(Long userId) {
        LambdaQueryWrapper<TeamGroup> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, TeamGroup::getUserId, userId);
        // 已进「最近删除」的群不出现在主列表：它们有自己的展示位置（回收站）
        wrapper.isNull(TeamGroup::getDeletedAt);
        return groupMapper.selectList(wrapper.orderByDesc(TeamGroup::getUpdatedAt));
    }

    /**
     * 「最近删除」的群（按删除时间倒序）。
     *
     * <p><b>为什么群要作为一条记录进回收站，而不是把角色会话逐条放进去</b>：
     * 一个群带 9~10 个角色会话（组长 + 帮手）。若逐条展示，用户看到的是十几条
     * 「组长 / 帮手1 / 帮手2……」，既认不出它们是同一个群，也无法正确处理——
     * 单独恢复某个角色会话只会得到一个群记录已不存在、工作目录已被清理的空壳。
     * 群的正确粒度是「整组」，恢复时连同成员、消息、任务、产物一起回来。
     *
     * @param ownerId 归属人 id；null 表示不过滤（后台全局视图用）
     */
    public List<TeamGroup> listDeleted(Long ownerId) {
        LambdaQueryWrapper<TeamGroup> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, TeamGroup::getUserId, ownerId);
        wrapper.isNotNull(TeamGroup::getDeletedAt);
        return groupMapper.selectList(wrapper.orderByDesc(TeamGroup::getDeletedAt));
    }

    /**
     * 读取一条属于该用户的群；不属于时抛 404（不是 403 —— 那会泄漏存在性）。
     *
     * <p>所有面向用户的入口都必须用它。无参版本只给内部链路
     * （已经确定归属的场景，如群内调度回调）。
     */
    public TeamGroup require(Long ownerId, Long groupId) {
        TeamGroup group = require(groupId);
        Ownership.assertOwned(group.getUserId(), ownerId, "群不存在");
        return group;
    }

    /** 读取群；不存在时 404（<b>不做归属校验</b>，见 {@link #require(Long, Long)}）。 */
    public TeamGroup require(Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        // 已软删除的群对正常链路等同于不存在：否则「删掉了还能点进去」
        if (group == null || group.getDeletedAt() != null) {
            throw new BizException(404, "群不存在");
        }
        return group;
    }

    /**
     * 读取群，<b>包括</b>已软删除的（回收站的恢复 / 彻底删除用）。
     *
     * <p>与 {@link #require(Long)} 分开而不是加 boolean 参数：两者语义相反，
     * 混在一个方法里迟早会有某个调用点漏传参数，把已删除的群当正常群放出去。
     */
    public TeamGroup requireIncludingDeleted(Long ownerId, Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            throw new BizException(404, "群不存在");
        }
        Ownership.assertOwned(group.getUserId(), ownerId, "群不存在");
        return group;
    }

    /** 按 uuid 读取群（URL 深链用）。 */
    public TeamGroup requireByUuid(String uuid) {
        TeamGroup group = groupMapper.selectOne(new LambdaQueryWrapper<TeamGroup>().eq(TeamGroup::getUuid, uuid));
        // 深链同样不该打开一个已删除的群
        if (group == null || group.getDeletedAt() != null) {
            throw new BizException(404, "群不存在");
        }
        return group;
    }

    /** 按 uuid 读取属于该用户的群（uuid 会出现在 URL 里，必须校验归属）。 */
    public TeamGroup requireByUuid(Long ownerId, String uuid) {
        TeamGroup group = requireByUuid(uuid);
        Ownership.assertOwned(group.getUserId(), ownerId, "群不存在");
        return group;
    }

    /** 群的成员列表（按展示顺序）。 */
    public List<TeamMember> members(Long groupId) {
        return memberMapper.selectList(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getGroupId, groupId)
                .orderByAsc(TeamMember::getSortOrder)
                .orderByAsc(TeamMember::getId));
    }

    /** 按 roleKey 取成员（不存在时 404：派活必须落在真实成员上，不能凭空造）。 */
    public TeamMember requireMember(Long groupId, String roleKey) {
        TeamMember member = memberMapper.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getGroupId, groupId)
                .eq(TeamMember::getRoleKey, roleKey));
        if (member == null) {
            throw new BizException(404, "该群不存在成员: " + roleKey);
        }
        return member;
    }

    /** 按展示名找成员（组长偶尔会写名字而不是 key，这里做一次容忍匹配）。 */
    public TeamMember findByDisplayName(Long groupId, String displayName) {
        if (!StringUtils.hasText(displayName)) {
            return null;
        }
        String target = displayName.trim();
        for (TeamMember member : members(groupId)) {
            if (target.equals(member.getDisplayName())) {
                return member;
            }
        }
        return null;
    }

    /** 群工作目录（不存在则按群记录重建，避免用户手工误删后整群不可用）。 */
    public Path groupDir(Long groupId) {
        return groupDir(require(groupId));
    }

    public Path groupDir(TeamGroup group) {
        // 一律按群 uuid 重建（幂等：已存在则不动）：用户手工删掉目录时，下一次派活也不至于失败。
        // 不用 root_path 里的路径直接建，是因为那个字段可能被改坏或指向别处。
        Path expected = teamWorkspaceService.createGroupDir(group.getUuid());
        String recorded = group.getRootPath();
        if (!StringUtils.hasText(recorded) || !expected.toString().equals(recorded.trim())) {
            // 记录缺失或与预期不符：以 uuid 推导出的路径为准，回写一次让展示与清理都对得上
            try {
                group.setRootPath(expected.toString());
                groupMapper.updateById(group);
            } catch (Exception e) {
                log.warn("回写群 {} 的目录路径失败: {}", group.getId(), e.getMessage());
            }
        }
        return expected;
    }

    @Transactional
    public TeamGroup create(String title, String goal) {
        return create(null, title, goal);
    }

    /**
     * 新建群（指定归属人）。
     *
     * @param ownerId 归属人 id；会写进角色会话的 user_id（角色会话本身不进用户端列表）
     */
    @Transactional
    public TeamGroup create(Long ownerId, String title, String goal) {
        String uuid = UUID.randomUUID().toString();
        Path root = teamWorkspaceService.createGroupDir(uuid);
        LocalDateTime now = LocalDateTime.now();
        TeamGroup group = new TeamGroup();
        group.setUuid(uuid);
        // 归属由服务端写入：群是聚合根，成员/消息/任务/产物都靠 group_id 归属
        group.setUserId(ownerId);
        group.setTitle(title == null ? "" : title.trim());
        group.setGoal(goal == null || goal.isBlank() ? null : goal.trim());
        group.setRootPath(root.toString());
        group.setStatus(STATUS_ACTIVE);
        group.setCreatedAt(now);
        group.setUpdatedAt(now);
        try {
            groupMapper.insert(group);
            TeamRoles.Role manager = TeamRoles.MANAGER_ROLE;
            createMember(
                    group,
                    ownerId,
                    TeamMember.KIND_MANAGER,
                    manager.roleKey(),
                    manager.displayName(),
                    manager.emoji(),
                    manager.duty(),
                    manager.prompt(),
                    0);
        } catch (RuntimeException e) {
            // 落库失败则清理刚建的目录与会话，避免留下无主数据
            log.error("创建群失败，回滚已建资源: {}", e.getMessage(), e);
            cleanupGroupResources(group);
            throw e;
        }
        log.info("已创建群 {}（{}），组长已就位", group.getId(), root);
        return group;
    }
    /** 为一个群创建成员：隐藏会话 + 工作区（指向群目录）+ 成员记录。 */
    private TeamMember createMember(
            TeamGroup group,
            Long ownerId,
            String kind,
            String roleKey,
            String displayName,
            String emoji,
            String duty,
            String prompt,
            int sortOrder) {
        Path root = Path.of(group.getRootPath());
        Workspace workspace = workspaceService.findOrCreateByPath(root.toString(), ownerId);

        ChatSession session = new ChatSession();
        session.setUuid(UUID.randomUUID().toString());
        // 角色会话记录归属人：它们不出现在用户端列表里（被 excludeTeamSessions 排除），
        // 但归属必须与建群者一致，否则这些会话会成为「无主数据」，
        // 将来按归属人做清理/统计时无法归属到任何人。
        session.setUserId(ownerId);
        session.setTitle(shortTitle(group, displayName));
        session.setWorkspaceId(workspace.getId());
        // 成员一律「全部允许」：群里所有人都在同一个工作目录里干活，
        // 工作区边界由工具层保证，业务层再按角色分权限只会让「某角色交不出文件」这类问题反复出现。
        session.setPermission(Permissions.ALLOW_ALL);
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.insert(session);

        TeamMember member = new TeamMember();
        member.setGroupId(group.getId());
        member.setRoleKey(roleKey);
        member.setRoleKind(kind);
        member.setDisplayName(displayName);
        member.setEmoji(emoji);
        member.setDuty(duty);
        member.setRolePrompt(prompt);
        member.setSessionId(session.getId());
        member.setWorkspaceId(workspace.getId());
        member.setStatus(MEMBER_IDLE);
        member.setEnabled(1);
        member.setSortOrder(sortOrder);
        member.setCreatedAt(LocalDateTime.now());
        memberMapper.insert(member);
        return member;
    }

    /**
     * 取群已有成员的会话归属人（用于后续新增成员时保持一致）。
     *
     * <p>为什么不把 ownerId 存到 team_group：本次改动的范围只是「会话」的归属，
     * 给群表加列属于另一件事；而角色会话本身就带着这个信息，读一次即可。
     * 读不到（历史群/数据异常）时返回 null——与升级前行为一致，不会让新增成员失败。
     */
    private Long ownerOfGroup(TeamGroup group) {
        try {
            for (TeamMember m : members(group.getId())) {
                if (m.getSessionId() == null) {
                    continue;
                }
                ChatSession s = sessionMapper.selectById(m.getSessionId());
                if (s != null && s.getUserId() != null) {
                    return s.getUserId();
                }
            }
        } catch (Exception e) {
            log.debug("读取群 {} 的角色会话归属人失败: {}", group.getId(), e.getMessage());
        }
        return null;
    }

    /**
     * 由组长点名新增一个帮手。
     *
     * <p>roleKey 由后端生成（{@code r1/r2/…}），<b>不采用模型给的 key</b>：
     * 它是目录/会话/任务表的外键，一旦允许外部字符串进来，就得再做一层白名单校验，
     * 而「后端自增」天然没有注入面。
     *
     * @param spec 组长给的角色的名字/头像/职责/工作要点（可以为空，会有兜底）
     * @return 新建的成员
     */
    @Transactional
    public TeamMember addMember(TeamGroup group, TeamPlan.RoleSpec spec) {
        List<TeamMember> existing = members(group.getId());
        long workerCount = existing.stream().filter(m -> !m.isManager()).count();
        if (workerCount >= TeamRoles.MAX_ROLES) {
            throw new BizException(400, "这个群的成员已达上限（" + TeamRoles.MAX_ROLES + " 人），无法再新增");
        }
        String displayName = StringUtils.hasText(spec.name()) ? spec.name().trim() : "帮手";
        if (displayName.length() > 32) {
            displayName = displayName.substring(0, 32);
        }
        // 同名成员直接复用：组长偶尔会用同一个名字重复点名，没必要建两个一样的人
        TeamMember same = findByDisplayName(group.getId(), displayName);
        if (same != null) {
            return same;
        }
        String roleKey = nextRoleKey(existing);
        String emoji = StringUtils.hasText(spec.emoji()) ? trimTo(spec.emoji().trim(), 16) : "🙋";
        String duty = StringUtils.hasText(spec.duty()) ? trimTo(spec.duty().trim(), 200) : "按组长安排做事";
        String prompt =
                StringUtils.hasText(spec.prompt()) ? spec.prompt().trim() : defaultWorkerPrompt(displayName, duty);
        int order = existing.stream()
                        .mapToInt(m -> m.getSortOrder() == null ? 0 : m.getSortOrder())
                        .max()
                        .orElse(0)
                + 1;
        TeamMember member = createMember(
                group, ownerOfGroup(group), TeamMember.KIND_WORKER, roleKey, displayName, emoji, duty, prompt, order);
        log.info("群 {} 新增成员 {}（{}）: {}", group.getId(), roleKey, displayName, duty);
        return member;
    }

    /** 生成下一个可用的帮手 key（r1、r2…）：只看当前成员，不依赖历史。 */
    private String nextRoleKey(List<TeamMember> existing) {
        int max = 0;
        for (TeamMember member : existing) {
            String key = member.getRoleKey();
            if (key != null && key.matches("r\\d{1,3}")) {
                try {
                    max = Math.max(max, Integer.parseInt(key.substring(1)));
                } catch (NumberFormatException ignored) {
                    // 非法形状的 key 直接跳过，不影响编号推进
                }
            }
        }
        // 上限 8 人，编号不会超过两位；仍做一次碰撞保护，避免并发建人时撞键
        for (int i = max + 1; i <= max + TeamRoles.MAX_ROLES + 2; i++) {
            String candidate = "r" + i;
            boolean taken = existing.stream().anyMatch(m -> candidate.equals(m.getRoleKey()));
            if (!taken) {
                return candidate;
            }
        }
        throw new BizException(400, "这个群没有可用的成员编号了");
    }

    /** 没写工作要点时的兜底提示词：让新成员至少知道自己在哪儿、该怎么交活。 */
    private String defaultWorkerPrompt(String name, String duty) {
        return "你是群里的【" + name + "】，职责是：" + duty + "。\n"
                + "组长会把具体任务告诉你，你只做这件事，做完直接说结论（做了什么、结果如何、有什么问题）。\n"
                + "产出文件就写在当前工作目录里，并说明文件名叫什么。不要写客套话。";
    }

    private String trimTo(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 隐藏会话的标题：让用户偶尔在设置里翻到时不至于全是「新会话」。 */
    private String shortTitle(TeamGroup group, String suffix) {
        String groupTitle = StringUtils.hasText(group.getTitle()) ? group.getTitle() : "新任务";
        String tail = "·" + suffix;
        int room = Math.max(0, 100 - tail.length());
        String head = groupTitle.length() > room ? groupTitle.substring(0, room) : groupTitle;
        return head + tail;
    }

    /** 清理群相关的全部资源（落库失败或删除群时用）。 */
    private void cleanupGroupResources(TeamGroup group) {
        try {
            if (group.getId() != null) {
                memberMapper.delete(new LambdaQueryWrapper<TeamMember>().eq(TeamMember::getGroupId, group.getId()));
            }
        } catch (Exception e) {
            log.warn("清理群成员失败: {}", e.getMessage());
        }
        try {
            if (group.getId() != null) {
                groupMapper.deleteById(group.getId());
            }
        } catch (Exception e) {
            log.warn("清理群记录失败: {}", e.getMessage());
        }
        try {
            if (StringUtils.hasText(group.getUuid())) {
                teamWorkspaceService.deleteGroupDir(group.getUuid());
            }
        } catch (Exception e) {
            log.warn("清理群目录失败: {}", e.getMessage());
        }
    }

    /** 更新群标题（未命名群首次对话时自动命名）。 */
    public void renameIfUnnamed(Long groupId, String seed) {
        TeamGroup group = require(groupId);
        if (StringUtils.hasText(group.getTitle())) {
            return;
        }
        String title = summarize(seed);
        if (title.isBlank()) {
            return;
        }
        group.setTitle(title);
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        // 隐藏会话的标题跟着改，便于在设置里辨认
        for (TeamMember member : members(groupId)) {
            if (member.getSessionId() == null) {
                continue;
            }
            ChatSession session = sessionMapper.selectById(member.getSessionId());
            if (session == null) {
                continue;
            }
            session.setTitle(shortTitle(group, member.getDisplayName()));
            sessionMapper.updateById(session);
        }
    }

    /** 取首行并截断到 20 字作为群标题。 */
    private String summarize(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String line = text.lines().findFirst().orElse(text).trim();
        return line.length() > 20 ? line.substring(0, 20) + "…" : line;
    }

    /** 重命名群（只改标题，不动其他字段）。 */
    public TeamGroup rename(Long groupId, String title) {
        TeamGroup group = require(groupId);
        if (title == null) {
            return group;
        }
        group.setTitle(title.trim());
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        return group;
    }

    /**
     * 保存组长拟定的计划。
     *
     * <p>计划同时更新 {@code plan_updated_at}：前端据此判断计划卡是否该重新拉取，
     * 而不用轮询整条群记录。
     */
    public void savePlan(Long groupId, TeamPlan.Plan plan) {
        TeamGroup group = require(groupId);
        String json = TeamPlanCodec.write(objectMapper, plan);
        if (json == null) {
            return;
        }
        group.setPlanJson(json);
        group.setPlanUpdatedAt(LocalDateTime.now());
        group.setUpdatedAt(LocalDateTime.now());
        // 目标也跟着对齐：组长规划时往往会补全用户含糊的表达，群详情头部展示的就是它
        if (StringUtils.hasText(plan.goal())) {
            group.setGoal(trimTo(plan.goal().trim(), 2000));
        }
        groupMapper.updateById(group);
    }

    /** 读取当前计划（无计划时返回空计划）。 */
    public TeamPlan.Plan planOf(TeamGroup group) {
        return TeamPlanCodec.parse(objectMapper, group.getPlanJson());
    }

    /** 刷新群的更新时间（有新消息/任务时调用，让列表按活跃度排序）。 */
    public void touch(Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            return;
        }
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
    }

    /** 更新成员运行状态。 */
    public void setMemberStatus(Long groupId, String roleKey, String status) {
        TeamMember member = memberMapper.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getGroupId, groupId)
                .eq(TeamMember::getRoleKey, roleKey));
        if (member == null) {
            return;
        }
        member.setStatus(status);
        memberMapper.updateById(member);
    }

    /**
     * 调整成员的模型 / 启用状态。
     *
     * <p>不再支持改权限：群内所有成员一律「全部允许」，见 {@link #createMember} 的说明。
     * 留着这个开关只会让用户以为"收紧某个人"有用，实际上工作目录是共用的。
     */
    public TeamMember updateMember(Long groupId, String roleKey, String model, Boolean enabled) {
        TeamMember member = requireMember(groupId, roleKey);
        if (model != null) {
            member.setModel(model.isBlank() ? null : model.trim());
        }
        if (enabled != null) {
            // 组长必须始终在岗：它是唯一的调度者，关掉整群就没法推进了
            if (member.isManager() && !enabled) {
                throw new BizException(400, "组长负责调度，不能停用");
            }
            member.setEnabled(enabled ? 1 : 0);
        }
        memberMapper.updateById(member);
        return member;
    }

    /** 移除某个帮手（组长点名加错人、或用户不想让他参与时）。 */
    public void removeMember(Long groupId, String roleKey) {
        TeamMember member = requireMember(groupId, roleKey);
        if (member.isManager()) {
            throw new BizException(400, "组长不能移除");
        }
        deleteHiddenSession(member);
        memberMapper.deleteById(member.getId());
        log.info("群 {} 已移除成员 {}", groupId, roleKey);
    }

    /** 封存群（只读）：封存后不再接受新消息触发调度。 */
    public TeamGroup archive(Long groupId) {
        TeamGroup group = require(groupId);
        group.setStatus(STATUS_ARCHIVED);
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        log.info("群 {} 已封存", groupId);
        return group;
    }

    /** 解封群。 */
    public TeamGroup unarchive(Long groupId) {
        TeamGroup group = require(groupId);
        group.setStatus(STATUS_ACTIVE);
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        return group;
    }

    /**
     * 删除群：<b>软删除</b>，移入「最近删除」。
     *
     * <p>这里什么都不真删——群记录、成员、消息、任务、产物、隐藏会话、群工作目录
     * 全部原样保留，只把 {@code team_group.deleted_at} 打上时间戳。真正清理由
     * {@link #purge(Long)} 负责，且只有用户明确点「彻底删除」才会走到。
     *
     * <p><b>为什么改成软删除</b>：原先是物理删除，一次手滑就永久失去整群的
     * 消息、任务、产物与工作目录，而且没有任何找回入口。用户通常是在群跑了很久、
     * 攒了一堆交付物之后才误点删除，代价与「删错一个空会话」完全不对等。
     *
     * <p><b>为什么不在删除时把角色会话也软删除</b>：那正是之前回收站被
     * 「组长 / 帮手1 / 帮手2…」灌满的原因。角色会话是群的内部组成部分，
     * 生命周期跟随群——群在回收站里作为<b>一条记录</b>出现，角色会话跟着它一起隐身，
     * 恢复时一起回来。逐个展示与逐个恢复都会得到指向空目录的僵尸会话。
     */
    @Transactional
    public void delete(Long groupId) {
        TeamGroup group = require(groupId);
        group.setDeletedAt(LocalDateTime.now());
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        log.info("群 {} 已移入最近删除（可恢复）", groupId);
    }

    /**
     * 从「最近删除」恢复一个群。
     *
     * <p>因为删除只打了标记，这里只需把 {@code deleted_at} 清空，成员/消息/任务/产物/
     * 工作目录都还在原处。少数情况下群工作目录可能已被外部清理，此时群仍可恢复，
     * 只是下次调度时工作目录会被重新创建。
     *
     * <p>必须用 UpdateWrapper 显式 {@code SET deleted_at = NULL}：MyBatis-Plus 默认
     * 字段策略是 NOT_NULL，{@code updateById} 会把值为 null 的字段整段跳过，
     * 于是「恢复」变成一次什么都没改的空写——用户点了恢复、提示成功，
     * 群却依旧留在最近删除里。这与 {@code SessionService#restore} 踩的是同一个坑。
     */
    @Transactional
    public TeamGroup restore(Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            throw new BizException(404, "群不存在");
        }
        if (group.getDeletedAt() == null) {
            // 已经恢复过（例如连点两次）：直接返回当前状态，不报错
            return group;
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = groupMapper.update(
                null,
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<TeamGroup>()
                        .eq(TeamGroup::getId, groupId)
                        .set(TeamGroup::getDeletedAt, null)
                        .set(TeamGroup::getUpdatedAt, now));
        if (updated == 0) {
            throw new BizException(404, "群不存在");
        }
        group.setDeletedAt(null);
        group.setUpdatedAt(now);
        log.info("群 {} 已从最近删除中恢复", groupId);
        return group;
    }

    /**
     * 彻底删除（不可恢复）：物理清除群及其全部数据。
     *
     * <p>只允许对<b>已软删除</b>的群生效——否则一个误发的请求就能跳过回收站直接毁掉数据。
     * 这与 {@code SessionService#purge} 是同一套约束。
     */
    @Transactional
    public void purge(Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            // 已被彻底删除：幂等返回，避免前端重复点击时报错
            return;
        }
        if (group.getDeletedAt() == null) {
            throw new BizException(409, "该群不在最近删除中，请先删除再彻底删除");
        }
        for (TeamMember member : members(groupId)) {
            deleteHiddenSession(member);
        }
        memberMapper.delete(new LambdaQueryWrapper<TeamMember>().eq(TeamMember::getGroupId, groupId));
        messageMapper.delete(new LambdaQueryWrapper<TeamMessage>().eq(TeamMessage::getGroupId, groupId));
        taskMapper.delete(new LambdaQueryWrapper<TeamTask>().eq(TeamTask::getGroupId, groupId));
        artifactMapper.delete(new LambdaQueryWrapper<TeamArtifact>().eq(TeamArtifact::getGroupId, groupId));
        groupMapper.deleteById(groupId);
        if (StringUtils.hasText(group.getUuid())) {
            teamWorkspaceService.deleteGroupDir(group.getUuid());
        }
        log.info("已彻底删除群 {}", groupId);
    }

    /**
     * 删除成员的隐藏会话（连同消息、远程审计、工作区记录；目录随群整体清理，不在此处置）。
     *
     * <p><b>为什么复用 SessionService#delete 而不是自己删</b>：那条链路已经包含「先中断后台生成
     * 并等待收尾 → 删消息 → 删会话 → 判断工作区是否已无会话」。少做任一步都会留下实际问题：
     * 不等收尾，后台线程会在删除后继续插入该会话的孤儿消息；不判断工作区孤儿，群工作区记录会残留。
     *
     * <p>额外的 {@code ssh_audit_log} 清理是本方法专有的：它按 session_id 关联，
     * 既不属于群级表（不会被群删除覆盖），也不在 SessionService 的清理范围内——
     * 不管就会成为永久孤儿记录。
     */
    private void deleteHiddenSession(TeamMember member) {
        if (member.getSessionId() == null) {
            return;
        }
        Long sessionId = member.getSessionId();
        boolean removed = false;
        try {
            sessionService.delete(sessionId);
            removed = true;
        } catch (Exception e) {
            // 会话可能已被用户单独删掉（隐藏会话在设置里可见）：此时按已清理处理，不该让删群整体失败。
            log.warn("删除成员 {} 的隐藏会话 {} 未成功: {}", member.getRoleKey(), sessionId, e.getMessage());
            removed = !sessionExists(sessionId);
        }
        if (!removed) {
            return;
        }
        try {
            sshAuditLogMapper.delete(new LambdaQueryWrapper<SshAuditLog>().eq(SshAuditLog::getSessionId, sessionId));
        } catch (Exception e) {
            log.warn("清理成员 {} 的远程审计记录失败: {}", member.getRoleKey(), e.getMessage());
        }
    }

    /** 会话是否仍存在于库中（用于区分「已被单独删除」与「删除真失败」）。 */
    private boolean sessionExists(Long sessionId) {
        try {
            return sessionMapper.selectById(sessionId) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 群内各成员的会话视图（供侧栏按「群 → 某个群 → 它的成员会话」三层展示）。
     *
     * <p>这些会话<b>不会</b>出现在普通会话列表里（见 SessionService#list 的排除逻辑）：
     * 它们由群自动创建，若混进会话栏，每建一个群就会凭空多出几个同名会话与同名分组。
     *
     * <p>只返回展示所需字段，不暴露工作目录绝对路径：侧栏不需要它，而路径属于本机实现细节。
     */
    public List<Map<String, Object>> sessionViews(Long groupId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TeamMember member : members(groupId)) {
            if (member.getSessionId() == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", member.getSessionId());
            item.put("roleKey", member.getRoleKey());
            item.put("displayName", member.getDisplayName());
            item.put("emoji", member.getEmoji() == null ? "" : member.getEmoji());
            item.put("isManager", member.isManager());
            item.put("status", member.getStatus());
            items.add(item);
        }
        return items;
    }

    /** 群成员视图（供前端展示：名称、职责、状态、是否可派活）。 */
    public List<Map<String, Object>> memberViews(Long groupId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TeamMember member : members(groupId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", member.getId());
            item.put("roleKey", member.getRoleKey());
            item.put("roleKind", member.getRoleKind());
            item.put("displayName", member.getDisplayName());
            // 会话 id 一并下发：前端要能凭它把「成员」映射成侧栏第三层那一行，
            // 否则组长新点名的帮手只出现在群页面里，侧栏永远停在进群那一刻的旧名单。
            item.put("sessionId", member.getSessionId());
            item.put("status", member.getStatus());
            item.put("enabled", member.getEnabled() != null && member.getEnabled() == 1);
            item.put("model", member.getModel());
            item.put("emoji", member.getEmoji() == null ? "" : member.getEmoji());
            item.put("duty", member.getDuty() == null ? "" : member.getDuty());
            item.put("isManager", member.isManager());
            items.add(item);
        }
        return items;
    }
}
