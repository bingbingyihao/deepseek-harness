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
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 删除项目群时「角色会话必须被连带清理」的约束。
 *
 * <p>为什么值得单测：这些会话是后端为每个角色建的<b>隐藏会话</b>，用户在界面上看不到它们的生命周期，
 * 因此一旦删群时漏掉，残留的 {@code chat_session} 行没有任何入口可以发现或清理——
 * 表现为侧栏里永远躺着几条点进去就报错的幽灵会话，而用户根本不知道它们从哪来。
 *
 * <p>同样重要的是「删群整体不该因为某一条会话删不掉而失败」：删到一半抛异常会让群记录还在，
 * 却已经丢了部分角色会话，比彻底不删更难收拾。
 */
class TeamGroupDeleteSessionsTest {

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
                teamWorkspaceService);
    }

    private TeamGroup group(long id) {
        TeamGroup group = new TeamGroup();
        group.setId(id);
        group.setUuid("0f4b0f6e-1111-4222-8333-444455556666");
        group.setTitle("测试群");
        group.setStatus(TeamGroupService.STATUS_ACTIVE);
        group.setCreatedAt(LocalDateTime.now());
        group.setUpdatedAt(LocalDateTime.now());
        return group;
    }

    private TeamMember member(long groupId, String roleKey, Long sessionId, Long workspaceId) {
        TeamMember member = new TeamMember();
        member.setGroupId(groupId);
        member.setRoleKey(roleKey);
        member.setSessionId(sessionId);
        member.setWorkspaceId(workspaceId);
        member.setSortOrder(1);
        return member;
    }

    /** 每个角色成员的隐藏会话都必须走会话删除链路（含消息、工作区收尾）。 */
    @Test
    void 删除群时逐个删除角色会话() {
        long groupId = 7L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(
                        member(groupId, TeamRoles.MANAGER, 101L, 11L),
                        member(groupId, TeamRoles.CODER, 102L, 12L),
                        member(groupId, TeamRoles.TESTER, 103L, 13L)));

        service.delete(groupId);

        verify(sessionService).delete(101L);
        verify(sessionService).delete(102L);
        verify(sessionService).delete(103L);
    }

    /** 已不存在的会话不该让删群整体失败（用户可能已在设置里单独删过）。 */
    @Test
    void 会话已不存在时仍然完成删除() {
        long groupId = 8L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.CODER, 201L, 21L)));
        // 模拟「会话已不存在」：删除抛异常，且库里也查不到
        doThrow(new RuntimeException("会话不存在")).when(sessionService).delete(201L);
        when(sessionMapper.selectById(201L)).thenReturn(null);

        service.delete(groupId);

        // 群本身仍要被删掉
        verify(groupMapper).deleteById(groupId);
    }

    /** 会话删除真失败（记录仍在）时，不要先清掉它的审计记录——留着还有排查价值。 */
    @Test
    void 会话删除失败且仍存在时保留审计记录() {
        long groupId = 9L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.DEPLOYER, 301L, 31L)));
        doThrow(new RuntimeException("数据库忙")).when(sessionService).delete(301L);
        ChatSession alive = new ChatSession();
        alive.setId(301L);
        when(sessionMapper.selectById(301L)).thenReturn(alive);

        service.delete(groupId);

        verify(sshAuditLogMapper, never()).delete(any(Wrapper.class));
    }

    /** 会话删成功后清理其远程审计记录（按 session_id 关联，不清理就是永久孤儿）。 */
    @Test
    void 会话删除成功后清理审计记录() {
        long groupId = 10L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.DEPLOYER, 401L, 41L)));

        service.delete(groupId);

        verify(sshAuditLogMapper).delete(any(Wrapper.class));
    }

    /** 没有任何会话的成员（历史上数据不全）不该 NPE，也不该中断其他清理。 */
    @Test
    void 成员无会话时跳过而不报错() {
        long groupId = 11L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.CODER, null, null)));

        service.delete(groupId);

        verify(sessionService, never()).delete(anyLong());
        verify(groupMapper).deleteById(groupId);
    }

    /** 群级数据必须都被清理：成员、消息、任务、产物、群记录、群目录。 */
    @Test
    void 删除群清理全部群级数据() {
        long groupId = 12L;
        TeamGroup group = group(groupId);
        when(groupMapper.selectById(groupId)).thenReturn(group);
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.delete(groupId);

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
     * 群列表要带上各角色的会话，供侧栏做「项目群 → 某个群 → 角色会话」三层展示。
     *
     * <p>同时守住一条边界：不能把沙箱绝对路径塞进返回体——侧栏不需要它，
     * 而本机路径属于实现细节，没必要下发到前端。
     */
    @Test
    void 群会话视图只暴露展示字段() {
        long groupId = 14L;
        TeamMember coder = member(groupId, TeamRoles.CODER, 601L, 61L);
        coder.setDisplayName("代码落地师");
        coder.setSandboxPath("/very/secret/sandbox/path");
        TeamMember manager = member(groupId, TeamRoles.MANAGER, 602L, 62L);
        manager.setDisplayName("项目经理");
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of(manager, coder));

        java.util.List<java.util.Map<String, Object>> views = service.sessionViews(groupId);

        assertEquals(2, views.size(), "每个有会话的成员都应出现");
        java.util.Map<String, Object> first = views.get(0);
        assertEquals(602L, first.get("id"));
        assertEquals("项目经理", first.get("displayName"));
        assertEquals(Boolean.TRUE, first.get("isManager"), "项目经理应被标记，侧栏据此加「调度」标签");
        assertFalse(first.containsKey("sandboxPath"), "不应下发沙箱绝对路径");
    }

    /** 没有会话的成员（历史数据不全）应被跳过，不能返回 id 为 null 的条目。 */
    @Test
    void 群会话视图跳过无会话成员() {
        long groupId = 15L;
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(member(groupId, TeamRoles.CODER, null, null)));

        assertTrue(service.sessionViews(groupId).isEmpty());
    }

    /** 多个成员共用同一工作区记录时，逐个清理也不该出问题（幂等兜底）。 */
    @Test
    void 多成员会话各自独立删除() {
        long groupId = 13L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId));
        when(memberMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(
                        member(groupId, TeamRoles.MANAGER, 501L, 51L),
                        member(groupId, TeamRoles.REQUIREMENT_COLLECTOR, 502L, 52L)));

        service.delete(groupId);

        verify(sessionService, times(2)).delete(anyLong());
        verify(sshAuditLogMapper, times(2)).delete(any(Wrapper.class));
    }
}
