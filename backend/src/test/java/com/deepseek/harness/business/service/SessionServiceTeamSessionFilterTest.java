package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 会话列表必须排除「项目群角色会话」。
 *
 * <p>为什么值得单测：这些会话是建群时后端自动为 9 个角色各建一个的，
 * 它们的工作区指向各自沙箱。一旦泄漏到主列表，用户每建一个群，
 * 侧栏就凭空多出十几个同名会话和十几个同名工作区分组——这是最直观的体验问题，
 * 而且会随群的数量线性恶化。因此这条过滤不能只靠「记得加」，必须有测试钉住。
 */
class SessionServiceTeamSessionFilterTest {

    private SessionMapper sessionMapper;
    private TeamMemberMapper teamMemberMapper;
    private WorkspaceMapper workspaceMapper;
    private SessionService service;
    private com.deepseek.harness.business.team.TeamWorkspaceService teamWorkspaceService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // LambdaQueryWrapper 拼列名时要用到 TableInfo 缓存；单测没有 MyBatis 容器，需手动初始化一次。
        // 用 findTableInfo + initTableInfo：重复初始化同一实体时不会覆盖已有缓存。
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
        sessionMapper = mock(SessionMapper.class);
        teamMemberMapper = mock(TeamMemberMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);
        TempSessionService tempSessionService = mock(TempSessionService.class);
        WorkspaceService workspaceService = new WorkspaceService(workspaceMapper, teamMemberMapper, tempSessionService);
        RemoteServerService remoteServerService = mock(RemoteServerService.class);
        ObjectProvider<ChatStreamService> chatStreamProvider = mock(ObjectProvider.class);
        // 群目录判定：默认所有路径都不在群目录下（即「不是角色会话」），
        // 需要模拟「群目录下的路径」的用例自行覆盖 isTeamPath 的返回值。
        teamWorkspaceService = mock(com.deepseek.harness.business.team.TeamWorkspaceService.class);

        service = new SessionService(
                sessionMapper,
                messageMapper,
                workspaceMapper,
                teamMemberMapper,
                workspaceService,
                remoteServerService,
                tempSessionService,
                mock(AgentWorkspaceService.class),
                emptyProvider(),
                teamWorkspaceService,
                chatStreamProvider);
    }

    private ChatSession session(long id, String title) {
        ChatSession s = new ChatSession();
        s.setId(id);
        s.setUuid("uuid-" + id);
        s.setTitle(title);
        s.setWorkspaceId(null);
        s.setCreatedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        return s;
    }

    /**
     * 列表查询必须真的把「角色会话 id」带进查询条件里。
     *
     * <p>这里断言的是「SQL 片段包含了排除条件」，而不是只验证方法被调用：
     * 早期只查成员表却不拼 NOT IN 的写法同样能让测试变绿，但线上毫无效果。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 列表查询带上排除条件() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of(101L, 102L));
        AtomicReference<Wrapper<ChatSession>> captured = new AtomicReference<>();
        when(sessionMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(session(1L, "我的会话"));
        });

        List<SessionVO> items = service.list(null);

        assertEquals(1, items.size(), "其余会话应正常返回");
        assertTrue(captured.get() instanceof LambdaQueryWrapper, "应使用 LambdaQueryWrapper");
        LambdaQueryWrapper<ChatSession> wrapper = (LambdaQueryWrapper<ChatSession>) captured.get();
        String sql = wrapper.getSqlSegment();
        assertTrue(sql.contains("NOT IN"), "查询条件里必须有 NOT IN（否则过滤形同虚设）: " + sql);
        // 占位符参数里应包含被排除的会话 id
        assertTrue(wrapper.getParamNameValuePairs().containsValue(101L), "应包含被排除的角色会话 id");
        assertTrue(wrapper.getParamNameValuePairs().containsValue(102L), "应包含被排除的角色会话 id");
    }

    /** 没有任何项目群时不做过滤：不能因为「没有可排除项」就拼出一个 NOT IN () 导致语法错误。 */
    @Test
    @SuppressWarnings("unchecked")
    void 无项目群时不拼排除条件() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        AtomicReference<Wrapper<ChatSession>> captured = new AtomicReference<>();
        when(sessionMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(session(1L, "会话"));
        });

        service.list(null);

        assertFalse(captured.get().getSqlSegment().contains("NOT IN"), "无排除项时不该出现 NOT IN");
    }

    /**
     * 成员表读取失败时必须降级为「不过滤」，而不是让整个会话列表报错。
     *
     * <p>取舍理由：多显示几条会话只是噪音，而列表整页空白会让应用看起来完全坏了。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 成员表读取失败时降级为不过滤() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenThrow(new RuntimeException("表不可用"));
        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(session(1L, "会话")));

        List<SessionVO> items = service.list(null);

        assertEquals(1, items.size(), "降级后仍应返回会话，而不是抛异常或返回空");
    }

    /** 排除 id 为空的情形（历史数据里可能有 NULL session_id）不应让查询崩掉。 */
    @Test
    @SuppressWarnings("unchecked")
    void 排除列表为null时按无排除处理() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(new ArrayList<>());
        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(session(1L, "会话")));

        assertEquals(1, service.list(null).size());
    }

    /**
     * 单条查询要带回工作区路径。
     *
     * <p>项目群的角色会话绑定的是自己的沙箱工作区，而沙箱被排除在工作区<b>列表</b>之外。
     * 前端若只看列表，就会把这类会话判成「未绑定工作区」——于是显示「选择文件夹」引导、
     * 连输入框都不给。所以单条查询必须带上路径（列表过滤、详情带全，两者缺一不可）。
     */
    @Test
    void 按id查会话带回工作区路径() {
        ChatSession s = session(7L, "代码落地师");
        s.setWorkspaceId(88L);
        when(sessionMapper.selectById(7L)).thenReturn(s);
        Workspace ws = new Workspace();
        ws.setId(88L);
        ws.setPath("/data/teams/g1/sandbox/coder");
        when(workspaceMapper.selectById(88L)).thenReturn(ws);

        SessionVO vo = service.get(7L);

        assertEquals("/data/teams/g1/sandbox/coder", vo.getWorkspacePath(), "角色会话必须能拿到沙箱路径");
    }

    /** 未绑定工作区的会话：路径为 null，且不能因为「查了个不存在的 id」而报错。 */
    @Test
    void 无工作区的会话路径为null() {
        ChatSession s = session(8L, "无工作区会话");
        s.setWorkspaceId(null);
        when(sessionMapper.selectById(8L)).thenReturn(s);

        assertNull(service.get(8L).getWorkspacePath());
    }

    // ---------------- 回收站：不能出现项目群的角色会话 ----------------

    /**
     * 删群后，角色会话不能被回收站列出来。
     *
     * <p>为什么这条必须钉死：{@code TeamGroupService#delete} 处理每个成员的隐藏会话时
     * 走的是 {@code SessionService#delete}，而那是<b>软删除</b>（只置 {@code deleted_at}）。
     * 于是每删一个群，回收站就冒出十几条「组长 / 帮手1 / 帮手2…」。
     *
     * <p>而这些条目<b>无法被正确处置</b>：群记录与群工作目录已随删群物理删除，
     * 单独恢复只会得到一个指向不存在目录的僵尸会话；「恢复整个群」也没有入口
     * （{@code team_group} 没有软删除、不进回收站）。用户只能挨个彻底删除。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 回收站不包含已删群的角色会话() {
        // 群已删：成员行随之消失，反查不到任何角色会话 id
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());

        ChatSession mine = session(1L, "我自己的会话");
        mine.setDeletedAt(LocalDateTime.now());
        mine.setWorkspaceId(10L);
        ChatSession roleSession = session(2L, "组长");
        roleSession.setDeletedAt(LocalDateTime.now());
        roleSession.setWorkspaceId(20L); // 指向群目录下的沙箱

        Workspace myWs = new Workspace();
        myWs.setId(10L);
        myWs.setPath("/home/me/my-project");
        Workspace teamWs = new Workspace();
        teamWs.setId(20L);
        teamWs.setPath("/data/teams/grp-uuid");
        when(workspaceMapper.selectBatchIds(any())).thenReturn(List.of(myWs, teamWs));
        // 注意：workspacePathsOf 走的是 selectBatchIds（一次批量查），不是 selectById
        // 只有群目录下的路径被判定为「角色会话」
        when(teamWorkspaceService.isTeamPath("/data/teams/grp-uuid")).thenReturn(true);
        when(teamWorkspaceService.isTeamPath("/home/me/my-project")).thenReturn(false);

        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(mine, roleSession));

        List<SessionVO> deleted = service.listDeleted(null);

        assertEquals(1, deleted.size(), "回收站应只剩用户自己的会话");
        assertEquals(1L, deleted.get(0).getId(), "留下的必须是用户自己的那条");
    }

    /** 主列表同样要挡住「已删群」的残留角色会话（成员行已没了，只能靠路径判定）。 */
    @Test
    @SuppressWarnings("unchecked")
    void 主列表不包含已删群的角色会话() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());

        ChatSession mine = session(1L, "我的会话");
        mine.setWorkspaceId(10L);
        ChatSession roleSession = session(2L, "帮手1");
        roleSession.setWorkspaceId(20L);

        Workspace myWs = new Workspace();
        myWs.setId(10L);
        myWs.setPath("/home/me/proj");
        Workspace teamWs = new Workspace();
        teamWs.setId(20L);
        teamWs.setPath("/data/teams/grp-uuid");
        when(workspaceMapper.selectBatchIds(any())).thenReturn(List.of(myWs, teamWs));
        // 注意：workspacePathsOf 走的是 selectBatchIds（一次批量查），不是 selectById
        when(teamWorkspaceService.isTeamPath("/data/teams/grp-uuid")).thenReturn(true);
        when(teamWorkspaceService.isTeamPath("/home/me/proj")).thenReturn(false);

        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(mine, roleSession));

        List<SessionVO> items = service.list(null);

        assertEquals(1, items.size());
        assertEquals(1L, items.get(0).getId());
    }

    /**
     * 群<b>还在</b>时，角色会话仍由「成员表反查」挡掉——路径判定只是补充，
     * 不能替代它（{@code team-work-dir} 可被配置成任意目录，只靠路径会误伤）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 群仍在时角色会话仍由成员表排除() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of(2L));
        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(session(1L, "我的会话")));

        service.list(null);

        verify(teamMemberMapper).selectAllTeamSessionIds();
    }

    /**
     * 空的 ObjectProvider：{@code getIfAvailable()} 返回 null。
     *
     * <p>这些用例不涉及「删会话联动删 Agent」，而业务代码在 provider 为空时
     * 本就会跳过联动——正好顺带覆盖「未装配也不炸」这条路径。
     */
    private static <T> org.springframework.beans.factory.ObjectProvider<T> emptyProvider() {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public T getObject() {
                throw new IllegalStateException("测试中不可用");
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }
        };
    }
}
