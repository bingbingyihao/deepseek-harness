package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 项目群软删除（回收站）的约束测试。
 *
 * <h2>为什么群要进回收站</h2>
 *
 * <p>删群以前是物理删除：群记录、消息、任务、产物、成员、角色会话与工作目录<b>一次性全清</b>，
 * 没有任何找回入口。而用户通常是在群跑了很久、攒了一堆交付物之后才误点删除——
 * 代价与「删错一个空会话」完全不对等。
 *
 * <h2>为什么群是「一条记录」，而不是把角色会话逐条放进去</h2>
 *
 * <p>一个群带 9~10 个角色会话（组长 + 帮手）。若逐条展示：
 * <ul>
 *   <li>用户看到的是十几条「组长 / 帮手1 / 帮手2……」，认不出它们属于同一个群；</li>
 *   <li>单独恢复某一条只会得到一个群记录已不存在、工作目录已被清理的空壳会话。</li>
 * </ul>
 * 群的正确粒度是「整组」——这正是本测试要钉住的语义。
 */
class TeamGroupRecycleBinTest {

    private static final String UUID = "0f4b0f6e-1111-4222-8333-444455556666";

    private TeamGroupMapper groupMapper;
    private TeamMemberMapper memberMapper;
    private TeamMessageMapper messageMapper;
    private TeamTaskMapper taskMapper;
    private TeamArtifactMapper artifactMapper;
    private SessionService sessionService;
    private TeamWorkspaceService teamWorkspaceService;
    private TeamGroupService service;

    @BeforeEach
    void setUp() {
        // LambdaQueryWrapper / LambdaUpdateWrapper 拼列名时要用到 TableInfo 缓存；
        // 单测没有 MyBatis 容器，需手动初始化一次（与 SessionService*Test 同样的处理）。
        if (com.baomidou.mybatisplus.core.metadata.TableInfoHelper.getTableInfo(TeamGroup.class) == null) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                    new org.apache.ibatis.builder.MapperBuilderAssistant(
                            new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                    TeamGroup.class);
        }
        groupMapper = mock(TeamGroupMapper.class);
        memberMapper = mock(TeamMemberMapper.class);
        messageMapper = mock(TeamMessageMapper.class);
        taskMapper = mock(TeamTaskMapper.class);
        artifactMapper = mock(TeamArtifactMapper.class);
        sessionService = mock(SessionService.class);
        teamWorkspaceService = mock(TeamWorkspaceService.class);
        service = new TeamGroupService(
                groupMapper,
                memberMapper,
                messageMapper,
                taskMapper,
                artifactMapper,
                mock(SessionMapper.class),
                mock(SshAuditLogMapper.class),
                mock(WorkspaceService.class),
                sessionService,
                teamWorkspaceService,
                new ObjectMapper());
    }

    private TeamGroup group(long id, Long ownerId, LocalDateTime deletedAt) {
        TeamGroup group = new TeamGroup();
        group.setId(id);
        group.setUserId(ownerId);
        group.setUuid(UUID);
        group.setTitle("测试群");
        group.setStatus(TeamGroupService.STATUS_ACTIVE);
        group.setDeletedAt(deletedAt);
        group.setCreatedAt(LocalDateTime.now());
        group.setUpdatedAt(LocalDateTime.now());
        return group;
    }

    /**
     * 删除群只打标记，<b>不碰任何数据</b>。
     *
     * <p>这是本次改造的核心：一旦 delete 里还有物理删除，回收站里的群就是空壳。
     */
    @Test
    void 删除群只打软删除标记() {
        long groupId = 7L;
        TeamGroup group = group(groupId, 1L, null);
        when(groupMapper.selectById(groupId)).thenReturn(group);

        service.delete(groupId);

        assertNotNull(group.getDeletedAt(), "必须设置 deletedAt");
        verify(groupMapper).updateById(group);
        // 任何真实数据都不该被清掉
        verify(memberMapper, never()).delete(any());
        verify(messageMapper, never()).delete(any());
        verify(taskMapper, never()).delete(any());
        verify(artifactMapper, never()).delete(any());
        verify(groupMapper, never()).deleteById(anyLong());
        verify(teamWorkspaceService, never()).deleteGroupDir(any());
    }

    /** 已删除的群对正常链路等同于不存在（否则删掉了还能点进去）。 */
    @Test
    void 已删除的群按不存在处理() {
        long groupId = 7L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId, 1L, LocalDateTime.now()));

        BizException e = assertThrows(BizException.class, () -> service.require(groupId));
        assertEquals(404, e.getCode(), "已删除的群应报 404，而不是让它可访问");
    }

    /** 未删除的群正常可读。 */
    @Test
    void 未删除的群仍可读取() {
        long groupId = 7L;
        TeamGroup group = group(groupId, 1L, null);
        when(groupMapper.selectById(groupId)).thenReturn(group);

        assertEquals(groupId, service.require(groupId).getId());
    }

    /** 回收站只能读到自己的群：别人的已删群不应出现。 */
    @Test
    @SuppressWarnings("unchecked")
    void 回收站按归属人隔离() {
        TeamGroup mine = group(1L, 1L, LocalDateTime.now());
        when(groupMapper.selectList(any(Wrapper.class))).thenReturn(List.of(mine));

        List<TeamGroup> deleted = service.listDeleted(1L);

        assertEquals(1, deleted.size());
        assertEquals(1L, deleted.get(0).getId());
    }

    /** 主列表必须排除已删除的群。 */
    @Test
    @SuppressWarnings("unchecked")
    void 主列表排除已删除的群() {
        org.mockito.ArgumentCaptor<Wrapper<TeamGroup>> captor = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
        when(groupMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.listAll(1L);

        verify(groupMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("deleted_at"), "主列表查询必须带 deleted_at 条件: " + sql);
        assertTrue(sql.contains("IS NULL"), "主列表必须排除已删除的群: " + sql);
    }

    /** 恢复：把 deleted_at 显式置 NULL 并返回群。 */
    @Test
    void 恢复群会清空删除标记() {
        long groupId = 7L;
        TeamGroup deleted = group(groupId, 1L, LocalDateTime.now());
        when(groupMapper.selectById(groupId)).thenReturn(deleted);
        when(groupMapper.update(isNull(), any())).thenReturn(1);

        TeamGroup restored = service.restore(groupId);

        assertNull(restored.getDeletedAt(), "恢复后 deletedAt 必须为 null");
        // 必须走 UpdateWrapper 显式 SET NULL：updateById 会跳过 null 字段，
        // 导致「点了恢复、提示成功、群却还在回收站里」（与 SessionService#restore 同一个坑）
        verify(groupMapper).update(isNull(), any());
        verify(groupMapper, never()).updateById(any(TeamGroup.class));
    }

    /** 重复恢复幂等：不报错、也不再写库。 */
    @Test
    void 重复恢复幂等() {
        long groupId = 7L;
        TeamGroup alive = group(groupId, 1L, null);
        when(groupMapper.selectById(groupId)).thenReturn(alive);

        TeamGroup restored = service.restore(groupId);

        assertNull(restored.getDeletedAt());
        verify(groupMapper, never()).update(any(), any());
    }

    /** 彻底删除：只有已软删除的群才允许，防止误发请求跳过回收站。 */
    @Test
    void 未删除的群不允许彻底删除() {
        long groupId = 7L;
        when(groupMapper.selectById(groupId)).thenReturn(group(groupId, 1L, null));

        BizException e = assertThrows(BizException.class, () -> service.purge(groupId));
        assertEquals(409, e.getCode(), "未进回收站的群应拒绝彻底删除");
        verify(groupMapper, never()).deleteById(anyLong());
    }

    /** 彻底删除：真正清掉群与其全部数据。 */
    @Test
    void 彻底删除会清掉群与全部数据() {
        long groupId = 7L;
        TeamGroup deleted = group(groupId, 1L, LocalDateTime.now());
        when(groupMapper.selectById(groupId)).thenReturn(deleted);
        when(memberMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        service.purge(groupId);

        verify(memberMapper).delete(any());
        verify(messageMapper).delete(any());
        verify(taskMapper).delete(any());
        verify(artifactMapper).delete(any());
        verify(groupMapper).deleteById(groupId);
        verify(teamWorkspaceService).deleteGroupDir(UUID);
    }

    /** 彻底删除一个已不存在的群：幂等返回，不报错（前端重复点击）。 */
    @Test
    void 彻底删除已不存在的群不报错() {
        long groupId = 7L;
        when(groupMapper.selectById(groupId)).thenReturn(null);

        service.purge(groupId);

        verify(groupMapper, never()).deleteById(anyLong());
    }
}
