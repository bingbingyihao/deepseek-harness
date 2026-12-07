package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 「最近删除」列表的耗时约束（回归保护）。
 *
 * <p><b>为什么要钉住这件事</b>：回收站列表曾经直接复用 {@code toVO}，而那个方法会为每一行
 * 调 {@code TempSessionService#statWorkDir}——递归遍历临时目录统计文件数与总字节。
 * 会话一旦进了回收站，这个统计既没有展示位、也永远没人用（它只为「删除前告诉用户
 * 会连多少文件一起删」服务），但目录里攒了上万个产物时一次 walk 就是几百毫秒到数秒，
 * 几十个回收站条目叠加起来，用户看到的就是「打开回收站要等很久」。
 *
 * <p>同一个 {@code toVO} 还会逐行 {@code selectById} 查服务器名（N+1），而回收站界面
 * 只显示标题与删除时间，服务器名根本用不到。
 *
 * <p>这类问题不会让任何功能报错，只表现为「慢」，所以必须用测试把
 * 「列表接口不做目录遍历、不做逐行查询」钉死：
 * <ul>
 *   <li>{@code statWorkDir} 一次都不许被调用；</li>
 *   <li>{@code nameOf}（单条查询）一次都不许被调用，改用批量 {@code namesOf}；</li>
 *   <li>返回的 VO 仍然带正确的临时标记与删除时间展示文案。</li>
 * </ul>
 */
class SessionServiceDeletedListCostTest {

    private SessionMapper sessionMapper;
    private WorkspaceMapper workspaceMapper;
    private TempSessionService tempSessionService;
    private RemoteServerService remoteServerService;
    private SessionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
        sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        TeamMemberMapper teamMemberMapper = mock(TeamMemberMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);
        tempSessionService = mock(TempSessionService.class);
        tempSessionService = mock(TempSessionService.class);
        remoteServerService = mock(RemoteServerService.class);
        WorkspaceService workspaceService = new WorkspaceService(workspaceMapper, teamMemberMapper, tempSessionService);
        ObjectProvider<ChatStreamService> chatStreamProvider = mock(ObjectProvider.class);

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
                mock(com.deepseek.harness.business.team.TeamWorkspaceService.class),
                chatStreamProvider);
    }

    private ChatSession deleted(Long id, Long workspaceId, Long serverId, LocalDateTime deletedAt) {
        ChatSession s = new ChatSession();
        s.setId(id);
        s.setUuid("uuid-" + id);
        s.setTitle("会话 " + id);
        s.setWorkspaceId(workspaceId);
        s.setServerId(serverId);
        s.setDeletedAt(deletedAt);
        s.setUpdatedAt(deletedAt);
        return s;
    }

    /** 两条已删除会话：一条带工作区、一条带服务器绑定。 */
    @SuppressWarnings("unchecked")
    private void stubTwoDeletedSessions() {
        LocalDateTime now = LocalDateTime.now();
        when(sessionMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(
                        deleted(1L, 11L, 21L, now.minusMinutes(30)), deleted(2L, null, null, now.minusDays(2))));

        Workspace w = new Workspace();
        w.setId(11L);
        w.setPath("/tmp/deepseek-harness/9f3c8a1e-4b2d-4c3e-8f5a-1b2c3d4e5f60");
        when(workspaceMapper.selectBatchIds(any())).thenReturn(List.of(w));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 列表不得逐个会话遍历临时目录() {
        stubTwoDeletedSessions();
        // 声明为临时路径：若实现仍走 toVO，就会真的去遍历目录
        when(tempSessionService.isTempPath(anyString())).thenReturn(true);
        when(remoteServerService.namesOf(any())).thenReturn(java.util.Map.of(21L, "生产机"));

        service.listDeleted();

        // 核心断言：一次目录遍历都不许发生
        verify(tempSessionService, never()).statWorkDir(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 列表不得逐行查询服务器名() {
        stubTwoDeletedSessions();
        when(tempSessionService.isTempPath(anyString())).thenReturn(false);
        when(remoteServerService.namesOf(any())).thenReturn(java.util.Map.of(21L, "生产机"));

        service.listDeleted();

        // 逐行 selectById 换成了批量查询：单条接口不该再被调用
        verify(remoteServerService, never()).nameOf(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 列表结果仍保留回收站需要的字段() {
        stubTwoDeletedSessions();
        when(tempSessionService.isTempPath(anyString())).thenReturn(true);
        when(remoteServerService.namesOf(any())).thenReturn(java.util.Map.of(21L, "生产机"));

        List<SessionVO> items = service.listDeleted();

        assertEquals(2, items.size(), "两条已删除会话都应返回");

        SessionVO first = items.get(0);
        assertEquals(1L, first.getId());
        assertTrue(first.isTemp(), "临时标记仍应按路径判断，保持与删除清理判据一致");
        assertEquals(0L, first.getTempFileCount(), "回收站不展示文件统计，应恒为 0");
        assertEquals(0L, first.getTempTotalBytes(), "回收站不展示字节统计，应恒为 0");
        assertEquals("生产机", first.getServerName(), "服务器名应来自批量查询结果");

        SessionVO second = items.get(1);
        assertEquals(2L, second.getId());
        assertFalse(second.isTemp(), "未绑定工作区的会话不算临时会话");
        assertTrue(second.getTime().contains("天前"), "展示文案应基于删除时间: " + second.getTime());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 展示文案优先使用删除时间而不是更新时间() {
        LocalDateTime deletedAt = LocalDateTime.of(2020, 1, 1, 0, 0);
        ChatSession session = deleted(3L, null, null, deletedAt);
        // 更新时间远晚于删除时间：文案若取错字段会显示「刚刚」
        session.setUpdatedAt(LocalDateTime.now());
        when(sessionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(session));
        when(tempSessionService.isTempPath(any())).thenReturn(false);
        when(remoteServerService.namesOf(any())).thenReturn(java.util.Map.of());

        List<SessionVO> items = service.listDeleted();

        assertEquals("上周", items.get(0).getTime(), "应基于 deletedAt 展示「多久前删的」，而不是 updatedAt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void 服务器名批量查询按会话聚合() {
        stubTwoDeletedSessions();
        when(tempSessionService.isTempPath(anyString())).thenReturn(false);
        when(remoteServerService.namesOf(any())).thenReturn(java.util.Map.of(21L, "生产机"));

        service.listDeleted();

        ArgumentCaptor<java.util.Collection<Long>> captor = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(remoteServerService).namesOf(captor.capture());
        assertEquals(List.of(21L), List.copyOf(captor.getValue()), "只应把真的有 serverId 的 id 传下去");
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
