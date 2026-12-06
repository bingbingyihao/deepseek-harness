package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.SshAuditLogMapper;
import com.deepseek.harness.business.dao.TeamArtifactMapper;
import com.deepseek.harness.business.dao.TeamGroupMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.TeamMessageMapper;
import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.WorkspaceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 删除群时「成员会话必须被连带清理」的约束。
 *
 * <p>为什么值得单测：这些会话是后端为每个成员建的<b>隐藏会话</b>，用户在界面上看不到它们的生命周期，
 * 因此一旦清理时漏掉，残留的 {@code chat_session} 行没有任何入口可以发现或清理——
 * 表现为侧栏里永远躺着几条点进去就报错的幽灵会话，而用户根本不知道它们从哪来。
 *
 * <p>同样重要的是「清理整体不该因为某一条会话删不掉而失败」：删到一半抛异常会让群记录还在，
 * 却已经丢了部分成员会话，比彻底不删更难收拾。
 *
 * <p><b>注意这些用例针对的是 {@code purge}（彻底删除），不是 {@code delete}</b>：
 * 群里改成软删除后，{@code delete} 只打 {@code deleted_at} 标记、不碰任何数据；
 * 真正的物理清理（成员会话、消息、任务、产物、工作目录）发生在用户点「彻底删除」时。
 * 把两者混在一处会让「回收站里的群是空壳」这类问题重新出现。
 */
class TeamGroupDeleteSessionsTest {

    private static final String UUID = "0f4b0f6e-1111-4222-8333-444455556666";

    private TeamGroupMapper groupMapper;
    private TeamMemberMapper memberMapper;
    private TeamMessageMapper messageMapper;
    private TeamTaskMapper taskMapper;
    private TeamArtifactMapper artifactMapper;
    private SessionMapper sessionMapper;
    private SshAuditLogMapper sshAuditLogMapper;
    private WorkspaceService workspaceService;
    private SessionService sessionService;
    private TeamWorkspaceService teamWorkspaceService;
    private TeamGroupService service;

    @BeforeEach
    void setUp() {
        groupMapper = mock(TeamGroupMapper.class);
        memberMapper = mock(TeamMemberMapper.class);
        messageMapper = mock(TeamMessageMapper.class);
        taskMapper = mock(TeamTaskMapper.class);
        artifactMapper = mock(TeamArtifactMapper.class);
        sessionMapper = mock(SessionMapper.class);
        sshAuditLogMapper = mock(SshAuditLogMapper.class);
        workspaceService = mock(WorkspaceService.class);
        sessionService = mock(SessionService.class);
        teamWorkspaceService = mock(TeamWorkspaceService.class);
        service = new TeamGroupService(
                groupMapper,
                memberMapper,
                messageMapper,
                taskMapper,
                artifactMapper,
                sessionMapper,
                sshAuditLogMapper,
                workspaceService,
                sessionService,
                teamWorkspaceService,
                new ObjectMapper());
    }

    private TeamGroup group(long id) {
        TeamGroup group = new TeamGroup();
        group.setId(id);
        group.setUuid(UUID);
        group.setTitle("测试群");
        group.setStatus(TeamGroupService.STATUS_ACTIVE);
        group.setCreatedAt(LocalDateTime.now());
        group.setUpdatedAt(LocalDateTime.now());
        return group;
    }

    /**
     * 以「已软删除」的状态彻底删除群。
     *
     * <p>purge 只在群已进回收站时允许（否则一个误发的请求就能跳过回收站直接毁数据），
     * 因此这里先把返回的群标记为已删除。
     */
    private void purgeDeletedGroup(long groupId) {
        TeamGroup g = group(groupId);
        g.setDeletedAt(LocalDateTime.now().minusMinutes(1));
        when(groupMapper.selectById(groupId)).thenReturn(g);
        service.purge(groupId);
    }

    private TeamMember member(long groupId, String roleKey, Long sessionId, Long workspaceId) {
        TeamMember member = new TeamMember();
        member.setGroupId(groupId);
        member.setRoleKey(roleKey);
        member.setRoleKind(TeamRoles.MANAGER.equals(roleKey) ? TeamMember.KIND_MANAGER : TeamMember.KIND_WORKER);
        member.setDisplayName(roleKey);
        member.setSessionId(sessionId);
        member.setWorkspaceId(workspaceId);
        member.setSortOrder(1);
        member.setEnabled(1);
        return member;
    }

    /** 每个成员的隐藏会话都必须走会话删除链路（含消息、工作区收尾）。 */
    @Test
    void 删除群时逐个删除成员会话() {
        long groupId = 7L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(
                        member(groupId, TeamRoles.MANAGER, 101L, 11L),
                        member(groupId, "r1", 102L, 11L),
                        member(groupId, "r2", 103L, 11L)));

        purgeDeletedGroup(groupId);

        verify(sessionService).delete(101L);
        verify(sessionService).delete(102L);
        verify(sessionService).delete(103L);
    }

    /** 已不存在的会话不该让删群整体失败（用户可能已在设置里单独删过）。 */
    @Test
    void 会话已不存在时仍然完成删除() {
        long groupId = 8L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(member(groupId, "r1", 201L, 21L)));
        // 模拟「会话已不存在」：删除抛异常，且库里也查不到
        doThrow(new RuntimeException("会话不存在")).when(sessionService).delete(201L);
        when(sessionMapper.selectById(201L)).thenReturn(null);

        purgeDeletedGroup(groupId);

        // 群本身仍要被删掉
        verify(groupMapper).deleteById(groupId);
    }

    /** 会话删除真失败（记录仍在）时，不要先清掉它的审计记录——留着还有排查价值。 */
    @Test
    void 会话删除失败且仍存在时保留审计记录() {
        long groupId = 9L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(member(groupId, "r1", 301L, 31L)));
        doThrow(new RuntimeException("数据库忙")).when(sessionService).delete(301L);
        ChatSession alive = new ChatSession();
        alive.setId(301L);
        when(sessionMapper.selectById(301L)).thenReturn(alive);

        purgeDeletedGroup(groupId);

        verify(sshAuditLogMapper, never()).delete(any(Wrapper.class));
    }

    /** 会话删成功后清理其远程审计记录（按 session_id 关联，不清理就是永久孤儿）。 */
    @Test
    void 会话删除成功后清理审计记录() {
        long groupId = 10L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(member(groupId, "r1", 401L, 41L)));

        purgeDeletedGroup(groupId);

        verify(sshAuditLogMapper).delete(any(Wrapper.class));
    }

    /** 没有任何会话的成员（数据不全）不该 NPE，也不该中断其他清理。 */
    @Test
    void 成员无会话时跳过而不报错() {
        long groupId = 11L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(member(groupId, "r1", null, null)));

        purgeDeletedGroup(groupId);

        verify(sessionService, never()).delete(anyLong());
        verify(groupMapper).deleteById(groupId);
    }

    /** 群级数据必须都被清理：成员、消息、任务、产物、群记录、群工作目录。 */
    @Test
    void 删除群清理全部群级数据() {
        long groupId = 12L;
        TeamGroup group = group(groupId);
        when(groupMapper.selectById(groupId)).thenReturn(group);
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        purgeDeletedGroup(groupId);

        verify(memberMapper).delete(any(Wrapper.class));
        verify(messageMapper).delete(any(Wrapper.class));
        verify(taskMapper).delete(any(Wrapper.class));
        verify(artifactMapper).delete(any(Wrapper.class));
        verify(groupMapper).deleteById(groupId);
        verify(teamWorkspaceService).deleteGroupDir(group.getUuid());
    }

    /** 群不存在时应当报 404，而不是静默成功（避免前端以为删掉了）。 */
    @Test
    void 删除不存在的群报404() {
        when(groupMapper.selectById(99L)).thenReturn(null);
        com.deepseek.harness.common.BizException e = org.junit.jupiter.api.Assertions.assertThrows(
                com.deepseek.harness.common.BizException.class, () -> service.delete(99L));
        assertEquals(404, e.getCode());
        verify(sessionService, never()).delete(anyLong());
    }

    /**
     * 群列表要带上各成员的会话，供侧栏做「群 → 某个群 → 成员会话」三层展示。
     *
     * <p>同时守住一条边界：不能把工作目录绝对路径塞进返回体——侧栏不需要它，
     * 而本机路径属于实现细节，没必要下发到前端。
     */
    @Test
    void 群会话视图只暴露展示字段() {
        long groupId = 14L;
        TeamMember worker = member(groupId, "r1", 601L, 61L);
        worker.setDisplayName("撰稿人");
        worker.setEmoji("✍️");
        TeamMember manager = member(groupId, TeamRoles.MANAGER, 602L, 62L);
        manager.setDisplayName("组长");
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(manager, worker));

        List<Map<String, Object>> views = service.sessionViews(groupId);

        assertEquals(2, views.size(), "每个有会话的成员都应出现");
        Map<String, Object> first = views.get(0);
        assertEquals(602L, first.get("id"));
        assertEquals("组长", first.get("displayName"));
        assertEquals(Boolean.TRUE, first.get("isManager"), "组长应被标记，侧栏据此加「组长」标签");
        assertFalse(first.containsKey("sandboxPath"), "不应下发工作目录绝对路径");
        assertFalse(first.containsKey("rootPath"), "不应下发工作目录绝对路径");
    }

    /** 没有会话的成员应被跳过，不能返回 id 为 null 的条目。 */
    @Test
    void 群会话视图跳过无会话成员() {
        long groupId = 15L;
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(member(groupId, "r1", null, null)));

        assertTrue(service.sessionViews(groupId).isEmpty());
    }

    /** 多个成员各自独立删除（全群共用一个工作区，但会话是各自的）。 */
    @Test
    void 多成员会话各自独立删除() {
        long groupId = 13L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.MANAGER, 501L, 51L), member(groupId, "r1", 502L, 51L)));

        purgeDeletedGroup(groupId);

        verify(sessionService, times(2)).delete(anyLong());
        verify(sshAuditLogMapper, times(2)).delete(any(Wrapper.class));
    }

    /** 移除单个帮手：删会话 + 删成员记录；组长不能被移除。 */
    @Test
    void 移除帮手连带清理其会话() {
        long groupId = 16L;
        TeamMember worker = member(groupId, "r1", 701L, 71L);
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(worker));
        when(memberMapper.selectOne(any(Wrapper.class))).thenReturn(worker);

        service.removeMember(groupId, "r1");

        verify(sessionService).delete(701L);
        verify(memberMapper).deleteById(org.mockito.ArgumentMatchers.<Long>any());
    }

    /** 组长不能被移除：它是唯一的调度者。 */
    @Test
    void 组长不能被移除() {
        long groupId = 17L;
        TeamMember manager = member(groupId, TeamRoles.MANAGER, 702L, 71L);
        when(memberMapper.selectOne(any(Wrapper.class))).thenReturn(manager);

        com.deepseek.harness.common.BizException e = org.junit.jupiter.api.Assertions.assertThrows(
                com.deepseek.harness.common.BizException.class, () -> service.removeMember(groupId, TeamRoles.MANAGER));
        assertEquals(400, e.getCode());
        verify(sessionService, never()).delete(anyLong());
    }
}
