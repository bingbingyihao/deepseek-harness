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
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.business.team.TeamRoles.Role;
import com.deepseek.harness.common.BizException;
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
 * 项目群的建立与成员管理。
 *
 * <p>建群做四件事：建群记录 → 建群目录（shared/ + sandbox/）→ 给每个角色建沙箱目录与隐藏会话
 * → 落成员记录。隐藏会话是关键：它让每个角色都能复用既有的模型调用、工具执行、上下文管理链路，
 * 而不需要为群聊另造一套 agent 执行器。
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

    /** 群列表（按更新时间倒序）。 */
    public List<TeamGroup> listAll() {
        return groupMapper.selectList(new LambdaQueryWrapper<TeamGroup>().orderByDesc(TeamGroup::getUpdatedAt));
    }

    /** 读取群；不存在时 404。 */
    public TeamGroup require(Long groupId) {
        TeamGroup group = groupMapper.selectById(groupId);
        if (group == null) {
            throw new BizException(404, "项目群不存在");
        }
        return group;
    }

    /** 按 uuid 读取群（URL 深链用）。 */
    public TeamGroup requireByUuid(String uuid) {
        TeamGroup group = groupMapper.selectOne(new LambdaQueryWrapper<TeamGroup>().eq(TeamGroup::getUuid, uuid));
        if (group == null) {
            throw new BizException(404, "项目群不存在");
        }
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
            throw new BizException(404, "该群不存在角色: " + roleKey);
        }
        return member;
    }

    /** 该角色的沙箱绝对路径（目录不存在时按记录路径重建）。 */
    public Path sandboxOf(TeamMember member) {
        Path root = groupRoot(member.getGroupId());
        return teamWorkspaceService.ensureSandbox(root, member.getRoleKey());
    }

    /** 群根目录（不存在则按群记录重建，避免用户手工误删后整群不可用）。 */
    public Path groupRoot(Long groupId) {
        TeamGroup group = require(groupId);
        return groupRoot(group);
    }

    public Path groupRoot(TeamGroup group) {
        String recorded = group.getRootPath();
        if (StringUtils.hasText(recorded)) {
            Path path = Path.of(recorded.trim()).toAbsolutePath().normalize();
            try {
                // 按群 uuid 重建目录结构（幂等：已存在则不动）：用户手工删掉 shared/ 或某个沙箱时，
                // 下一次派活也不至于因目录缺失而失败。重建只做 createDirectories，不会清空已有内容。
                Path expected = teamWorkspaceService
                        .parentDir()
                        .resolve(group.getUuid())
                        .normalize();
                if (expected.equals(path)) {
                    teamWorkspaceService.createGroupDirs(group.getUuid());
                }
            } catch (Exception e) {
                log.warn("项目群 {} 的根目录重建失败，沿用记录路径 {}: {}", group.getId(), path, e.getMessage());
            }
            return path;
        }
        return teamWorkspaceService.createGroupDirs(group.getUuid());
    }

    /**
     * 新建项目群：建目录 + 建成员沙箱与隐藏会话 + 落成员记录。
     *
     * <p>为什么整体加事务：成员与隐藏会话是成对出现的，任何一步失败留下半成品
     * （有成员没会话、有会话没沙箱）都会在后续派活时炸出难懂的 404。失败时把已建目录清理掉。
     *
     * @param title 群标题（可空，首条消息自动命名）
     * @param goal 项目目标（可空）
     */
    @Transactional
    public TeamGroup create(String title, String goal) {
        String uuid = UUID.randomUUID().toString();
        Path root = teamWorkspaceService.createGroupDirs(uuid);
        LocalDateTime now = LocalDateTime.now();
        TeamGroup group = new TeamGroup();
        group.setUuid(uuid);
        group.setTitle(title == null ? "" : title.trim());
        group.setGoal(goal == null || goal.isBlank() ? null : goal.trim());
        group.setRootPath(root.toString());
        group.setCurrentStage(TeamRoles.STAGE_REQUIREMENT);
        group.setStatus(STATUS_ACTIVE);
        group.setCreatedAt(now);
        group.setUpdatedAt(now);
        try {
            groupMapper.insert(group);
            // 项目经理也建成员记录（它有自己的隐藏会话与沙箱）：前端成员面板要显示它，
            // 且它同样需要一处工作目录用来放「调度记录 / 阶段小结」这类东西。
            createMember(group, TeamRoles.MANAGER_ROLE, 0);
            int order = 1;
            for (Role role : TeamRoles.all()) {
                createMember(group, role, order++);
            }
        } catch (RuntimeException e) {
            // 落库失败则清理刚建的目录与隐藏会话，避免留下无主数据
            log.error("创建项目群失败，回滚已建资源: {}", e.getMessage(), e);
            cleanupGroupResources(group);
            throw e;
        }
        log.info("已创建项目群 {}（{}），成员 {} 个", group.getId(), root, TeamRoles.all().size() + 1);
        return group;
    }

    /** 为群创建一个角色成员：沙箱目录 + 工作区 + 隐藏会话 + 成员记录。 */
    private void createMember(TeamGroup group, Role role, int sortOrder) {
        Path root = Path.of(group.getRootPath());
        Path sandbox = teamWorkspaceService.ensureSandbox(root, role.roleKey());
        Workspace workspace = workspaceService.findOrCreateByPath(sandbox.toString());

        ChatSession session = new ChatSession();
        session.setUuid(UUID.randomUUID().toString());
        session.setTitle(shortTitle(group, role));
        session.setWorkspaceId(workspace.getId());
        // 角色默认权限落到会话上：ChatStreamService 按会话/全局取值，这里显式固定，
        // 避免用户把全局权限改成「禁止」后所有角色都干不了活（那是给普通对话用的开关）
        session.setPermission(role.defaultPermission());
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.insert(session);

        TeamMember member = new TeamMember();
        member.setGroupId(group.getId());
        member.setRoleKey(role.roleKey());
        member.setDisplayName(role.displayName());
        member.setSessionId(session.getId());
        member.setWorkspaceId(workspace.getId());
        member.setSandboxPath(sandbox.toString());
        member.setPermission(role.defaultPermission());
        member.setStatus(MEMBER_IDLE);
        member.setEnabled(1);
        member.setSortOrder(sortOrder);
        member.setCreatedAt(LocalDateTime.now());
        memberMapper.insert(member);
    }

    /** 隐藏会话的标题：让用户偶尔在设置里翻到时不至于全是「新会话」。 */
    private String shortTitle(TeamGroup group, Role role) {
        String groupTitle = StringUtils.hasText(group.getTitle()) ? group.getTitle() : "新项目";
        String suffix = "·" + role.displayName();
        int room = Math.max(0, 100 - suffix.length());
        String head = groupTitle.length() > room ? groupTitle.substring(0, room) : groupTitle;
        return head + suffix;
    }

    /** 清理群相关的全部资源（落库失败或删除群时用）。 */
    private void cleanupGroupResources(TeamGroup group) {
        try {
            if (group.getId() != null) {
                memberMapper.delete(new LambdaQueryWrapper<TeamMember>().eq(TeamMember::getGroupId, group.getId()));
            }
        } catch (Exception e) {
            log.warn("清理项目群成员失败: {}", e.getMessage());
        }
        try {
            if (group.getId() != null) {
                groupMapper.deleteById(group.getId());
            }
        } catch (Exception e) {
            log.warn("清理项目群记录失败: {}", e.getMessage());
        }
        try {
            if (StringUtils.hasText(group.getUuid())) {
                teamWorkspaceService.deleteGroupDir(group.getUuid());
            }
        } catch (Exception e) {
            log.warn("清理项目群目录失败: {}", e.getMessage());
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
            Role role = TeamRoles.find(member.getRoleKey()).orElse(null);
            if (role == null || member.getSessionId() == null) {
                continue;
            }
            ChatSession session = sessionMapper.selectById(member.getSessionId());
            if (session == null) {
                continue;
            }
            session.setTitle(shortTitle(group, role));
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

    /** 更新群阶段（仅用于展示与拼上下文）。 */
    public void updateStage(Long groupId, String stage) {
        if (!StringUtils.hasText(stage)) {
            return;
        }
        TeamGroup group = require(groupId);
        if (stage.equals(group.getCurrentStage())) {
            return;
        }
        group.setCurrentStage(stage.trim());
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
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
     * 调整成员的权限 / 模型 / 启用状态。
     *
     * <p>权限同时写到隐藏会话上：{@code ChatStreamService} 是按会话读权限的，
     * 只改成员表不改会话，会导致「界面上改了但 agent 还按老权限干活」。
     */
    public TeamMember updateMember(Long groupId, String roleKey, String permission, String model, Boolean enabled) {
        TeamMember member = requireMember(groupId, roleKey);
        if (permission != null) {
            String value = permission.trim();
            if (!value.isEmpty() && !Permissions.isValid(value)) {
                throw new BizException(400, "非法权限值: " + value);
            }
            member.setPermission(value.isEmpty() ? null : value);
            syncSessionPermission(member);
        }
        if (model != null) {
            member.setModel(model.isBlank() ? null : model.trim());
        }
        if (enabled != null) {
            // 项目经理必须始终在岗：它是唯一的调度者，关掉整群就没法推进了
            if (TeamRoles.MANAGER.equals(roleKey) && !enabled) {
                throw new BizException(400, "项目经理负责调度，不能停用");
            }
            member.setEnabled(enabled ? 1 : 0);
        }
        memberMapper.updateById(member);
        return member;
    }

    /** 成员权限同步到其隐藏会话（会话级覆盖优先于全局配置）。 */
    private void syncSessionPermission(TeamMember member) {
        if (member.getSessionId() == null) {
            return;
        }
        ChatSession session = sessionMapper.selectById(member.getSessionId());
        if (session == null) {
            return;
        }
        String permission = member.getPermission();
        if (!StringUtils.hasText(permission)) {
            Role role = TeamRoles.find(member.getRoleKey()).orElse(null);
            permission = role == null ? Permissions.READ_ONLY : role.defaultPermission();
        }
        session.setPermission(permission);
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
    }

    /** 封存群（只读）：封存后不再接受新消息触发调度。 */
    public TeamGroup archive(Long groupId) {
        TeamGroup group = require(groupId);
        group.setStatus(STATUS_ARCHIVED);
        group.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(group);
        log.info("项目群 {} 已封存", groupId);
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
     * 删除群及其全部数据：群消息、任务、产物、成员、隐藏会话与其消息、群目录。
     *
     * <p>隐藏会话必须一起删：它们的工作区是指向群目录的沙箱，留下就是一堆
     * 永远进不去的空会话；同时它们占着 {@code chat_session} 表，会让侧栏出现幽灵条目。
     */
    @Transactional
    public void delete(Long groupId) {
        TeamGroup group = require(groupId);
        for (TeamMember member : members(groupId)) {
            deleteHiddenSession(member);
        }
        memberMapper.delete(new LambdaQueryWrapper<TeamMember>().eq(TeamMember::getGroupId, groupId));
        messageMapper.delete(new LambdaQueryWrapper<TeamMessage>().eq(TeamMessage::getGroupId, groupId));
        taskMapper.delete(new LambdaQueryWrapper<TeamTask>().eq(TeamTask::getGroupId, groupId));
        artifactMapper.delete(new LambdaQueryWrapper<com.deepseek.harness.business.pojo.entity.TeamArtifact>()
                .eq(com.deepseek.harness.business.pojo.entity.TeamArtifact::getGroupId, groupId));
        groupMapper.deleteById(groupId);
        if (StringUtils.hasText(group.getUuid())) {
            teamWorkspaceService.deleteGroupDir(group.getUuid());
        }
        log.info("已删除项目群 {}", groupId);
    }

    /**
     * 删除成员的隐藏会话（连同消息、远程审计、工作区记录；目录随群整体清理，不在此处置）。
     *
     * <p><b>为什么复用 SessionService#delete 而不是自己删</b>：那条链路已经包含「先中断后台生成
     * 并等待收尾 → 删消息 → 删会话 → 判断工作区是否已无会话」。少做任一步都会留下实际问题：
     * 不等收尾，后台线程会在删除后继续插入该会话的孤儿消息；不判断工作区孤儿，沙箱工作区记录会残留。
     * 两条删除路径各写一套，迟早分叉成「普通会话删得干净、群里的角色会话删不干净」。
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
            // 但如果会话仍在，说明删除真失败了——那就别动它的审计记录，留着还有排查价值。
            log.warn("删除角色 {} 的隐藏会话 {} 未成功: {}", member.getRoleKey(), sessionId, e.getMessage());
            removed = !sessionExists(sessionId);
        }
        if (!removed) {
            return;
        }
        // 远程审计：按会话关联但不随会话链路清理（既不在群级表里，也不在 SessionService 的范围内），
        // 只在这里兜住；顺序放在会话删成功之后，避免「会话没删掉、审计记录却先没了」。
        try {
            sshAuditLogMapper.delete(new LambdaQueryWrapper<SshAuditLog>().eq(SshAuditLog::getSessionId, sessionId));
        } catch (Exception e) {
            log.warn("清理角色 {} 的远程审计记录失败: {}", member.getRoleKey(), e.getMessage());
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
     * 群内各角色的会话视图（供侧栏按「项目群 → 某个群 → 它的角色会话」三层展示）。
     *
     * <p>这些会话<b>不会</b>出现在普通会话列表里（见 SessionService#list 的排除逻辑）：
     * 它们由群自动创建，若混进会话栏，每建一个群就会凭空多出十几个同名会话与同名分组。
     *
     * <p>只返回展示所需字段，不暴露沙箱绝对路径：侧栏不需要它，而路径属于本机实现细节。
     */
    public List<Map<String, Object>> sessionViews(Long groupId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TeamMember member : members(groupId)) {
            if (member.getSessionId() == null) {
                continue;
            }
            Role role = TeamRoles.find(member.getRoleKey()).orElse(null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", member.getSessionId());
            item.put("roleKey", member.getRoleKey());
            item.put("displayName", member.getDisplayName());
            item.put("emoji", role == null ? "" : role.emoji());
            item.put("isManager", role != null && role.isManager());
            item.put("status", member.getStatus());
            items.add(item);
        }
        return items;
    }

    /** 群成员状态视图（供前端展示：名称、职责、状态、是否可派活）。 */
    public List<Map<String, Object>> memberViews(Long groupId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TeamMember member : members(groupId)) {
            Role role = TeamRoles.find(member.getRoleKey()).orElse(null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", member.getId());
            item.put("roleKey", member.getRoleKey());
            item.put("displayName", member.getDisplayName());
            item.put("status", member.getStatus());
            item.put("enabled", member.getEnabled() != null && member.getEnabled() == 1);
            item.put("permission", member.getPermission());
            item.put("model", member.getModel());
            item.put("sandboxPath", member.getSandboxPath());
            item.put("stage", role == null ? null : role.stage());
            item.put("emoji", role == null ? "" : role.emoji());
            item.put("duty", role == null ? "" : role.duty());
            item.put("canWrite", role != null && TeamRoles.canWrite(role.roleKey()));
            items.add(item);
        }
        return items;
    }
}
