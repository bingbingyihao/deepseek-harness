package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 存量清理器的安全边界测试。
 *
 * <p>这是一个<b>启动时执行物理删除</b>的组件，判据写错就会删掉用户的真实会话，
 * 所以每条边界都必须单独钉住：
 *
 * <ul>
 *   <li>只删<b>已软删除</b>的：正常会话碰都不能碰；</li>
 *   <li>只删<b>反查不到成员</b>的：群还在的角色会话不能动（群还要用）；</li>
 *   <li>只删工作区<b>位于群父目录下</b>的：用户自己的项目目录绝不能被误判。</li>
 * </ul>
 */
class TeamSessionGarbageCollectorTest {

    private SessionMapper sessionMapper;
    private WorkspaceMapper workspaceMapper;
    private TeamMemberMapper teamMemberMapper;
    private TeamWorkspaceService teamWorkspaceService;
    private TeamSessionGarbageCollector collector;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);
        teamMemberMapper = mock(TeamMemberMapper.class);
        teamWorkspaceService = mock(TeamWorkspaceService.class);
        collector =
                new TeamSessionGarbageCollector(sessionMapper, workspaceMapper, teamMemberMapper, teamWorkspaceService);
    }

    private ChatSession session(long id, Long workspaceId, boolean deleted) {
        ChatSession s = new ChatSession();
        s.setId(id);
        s.setUuid("uuid-" + id);
        s.setTitle("会话 " + id);
        s.setWorkspaceId(workspaceId);
        if (deleted) {
            s.setDeletedAt(LocalDateTime.now());
        }
        s.setCreatedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        return s;
    }

    private Workspace workspace(long id, String path) {
        Workspace w = new Workspace();
        w.setId(id);
        w.setPath(path);
        return w;
    }

    /** 已删群残留的角色会话：应当被清掉。 */
    @Test
    void 清理已删群残留的角色会话() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of(session(9L, 20L, true)));
        when(workspaceMapper.selectById(20L)).thenReturn(workspace(20L, "/data/teams/grp-uuid"));
        when(teamWorkspaceService.isTeamPath("/data/teams/grp-uuid")).thenReturn(true);

        int removed = collector.collect();

        assertEquals(1, removed);
        verify(sessionMapper).deleteById(9L);
    }

    /** 群还在（成员表能反查到）：角色会话绝不能动。 */
    @Test
    void 群仍在时不清理角色会话() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of(9L));
        when(sessionMapper.selectList(any())).thenReturn(List.of(session(9L, 20L, true)));
        when(workspaceMapper.selectById(20L)).thenReturn(workspace(20L, "/data/teams/grp-uuid"));
        when(teamWorkspaceService.isTeamPath("/data/teams/grp-uuid")).thenReturn(true);

        assertEquals(0, collector.collect());
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    /** 用户自己的已删除会话（工作区不在群目录下）：不能删。 */
    @Test
    void 不清理用户自己的已删会话() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of(session(5L, 10L, true)));
        when(workspaceMapper.selectById(10L)).thenReturn(workspace(10L, "/home/me/my-project"));
        when(teamWorkspaceService.isTeamPath("/home/me/my-project")).thenReturn(false);

        assertEquals(0, collector.collect());
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    /** 正常（未删除）会话无论在哪，都不该被这个清理器碰到。 */
    @Test
    void 不清理未删除的会话() {
        // 未删除的会话压根不在候选集里（查询条件是 deleted_at IS NOT NULL）
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, collector.collect());
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    /** 没有候选行时直接返回 0，不做任何多余查询/删除。 */
    @Test
    void 无候选时不做任何删除() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, collector.collect());
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    /** 工作区查不到（已被清理）时按「不是角色会话」处理，宁可不删。 */
    @Test
    void 工作区缺失时不删除() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of(session(7L, 30L, true)));
        when(workspaceMapper.selectById(30L)).thenReturn(null);

        assertEquals(0, collector.collect());
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    /** 成员表读取失败时按「无现存成员」处理，但仍受路径判据约束（不会误删用户会话）。 */
    @Test
    void 成员表异常时仍只删群目录下的会话() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenThrow(new RuntimeException("表不可用"));
        when(sessionMapper.selectList(any())).thenReturn(List.of(session(9L, 20L, true), session(5L, 10L, true)));
        when(workspaceMapper.selectById(20L)).thenReturn(workspace(20L, "/data/teams/grp-uuid"));
        when(workspaceMapper.selectById(10L)).thenReturn(workspace(10L, "/home/me/proj"));
        when(teamWorkspaceService.isTeamPath("/data/teams/grp-uuid")).thenReturn(true);
        when(teamWorkspaceService.isTeamPath("/home/me/proj")).thenReturn(false);

        assertEquals(1, collector.collect());
        verify(sessionMapper).deleteById(9L);
        verify(sessionMapper, never()).deleteById(5L);
    }

    /** run() 内部异常不向外抛：清理失败绝不能影响启动。 */
    @Test
    void 启动失败不影响应用启动() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenThrow(new RuntimeException("数据库不可用"));

        // 不抛异常即通过
        collector.run(null);
    }
}
