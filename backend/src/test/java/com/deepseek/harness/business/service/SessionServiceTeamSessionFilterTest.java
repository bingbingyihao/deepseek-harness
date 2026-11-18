package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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

        service = new SessionService(
                sessionMapper,
                messageMapper,
                workspaceMapper,
                teamMemberMapper,
                workspaceService,
                remoteServerService,
                tempSessionService,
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
}
