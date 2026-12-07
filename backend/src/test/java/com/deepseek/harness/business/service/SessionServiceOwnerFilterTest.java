package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.common.BizException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 会话归属人隔离。
 *
 * <p><b>为什么这组测试必须存在</b>：隔离失效不会报错、不会日志告警，
 * 只会让 A 在列表里看到 B 的会话——而这类问题一旦上线，暴露的已经是真实对话内容。
 * 更危险的是「列表过滤了但详情没过滤」这种半吊子实现：它在肉眼测试时完全正常
 * （因为界面只从列表点进去），却能被人拿着 id 直接读到别人的数据。
 *
 * <p>因此这里<b>分别钉住两个层面</b>：
 * <ul>
 *   <li>SQL 层面：列表查询真的把 {@code user_id} 拼进了 WHERE（而非只在内存里筛）；</li>
 *   <li>访问控制层面：按 id 取别人的会话必须抛 404（而不是返回数据、也不是 403）。</li>
 * </ul>
 */
class SessionServiceOwnerFilterTest {

    private SessionMapper sessionMapper;
    private TeamMemberMapper teamMemberMapper;
    private SessionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
        sessionMapper = mock(SessionMapper.class);
        teamMemberMapper = mock(TeamMemberMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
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
                mock(AgentWorkspaceService.class),
                emptyProvider(),
                mock(com.deepseek.harness.business.team.TeamWorkspaceService.class),
                chatStreamProvider);
    }

    private ChatSession session(long id, Long userId) {
        ChatSession s = new ChatSession();
        s.setId(id);
        s.setUuid("uuid-" + id);
        s.setTitle("会话 " + id);
        s.setUserId(userId);
        s.setCreatedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        return s;
    }

    /**
     * 列表查询必须把 user_id 拼进 SQL。
     *
     * <p>断言 SQL 片段而不是「方法被调用过」：早期很容易写成「查出全部再在内存里
     * 按 userId 过滤」，那样测试依然绿、功能看起来也对，但全表扫描会把所有用户的数据
     * 读进同一个进程——既慢，又让「隔离」变成一层随时可能被绕过的装饰。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 列表查询带上归属人条件() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        AtomicReference<Wrapper<ChatSession>> captured = new AtomicReference<>();
        when(sessionMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of(session(1L, 7L));
        });

        service.list(7L, null);

        LambdaQueryWrapper<ChatSession> wrapper = (LambdaQueryWrapper<ChatSession>) captured.get();
        String sql = wrapper.getSqlSegment();
        assertTrue(sql.contains("user_id"), "查询条件里必须有 user_id（否则隔离形同虚设）: " + sql);
        assertTrue(wrapper.getParamNameValuePairs().containsValue(7L), "绑定值应包含归属人 id");
    }

    /**
     * ownerId 为 null 时<b>不加</b>归属条件。
     *
     * <p>内部链路（ChatStreamService、工具层）与后台全局视图依赖这个语义。
     * 如果哪天有人「顺手」把 null 当成「查不到任何人」，这些链路会集体失效，
     * 而症状是「AI 突然说会话不存在」——极难联想到这里。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 内部链路传null时不加归属条件() {
        when(teamMemberMapper.selectAllTeamSessionIds()).thenReturn(List.of());
        AtomicReference<Wrapper<ChatSession>> captured = new AtomicReference<>();
        when(sessionMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of();
        });

        service.list(null, null);

        String sql = captured.get().getSqlSegment();
        assertTrue(!sql.contains("user_id"), "ownerId 为 null 时不该出现 user_id 条件: " + sql);
    }

    /** 回收站同样要按归属人过滤（恢复/彻底删除按钮就在这个列表上）。 */
    @Test
    @SuppressWarnings("unchecked")
    void 回收站查询带上归属人条件() {
        AtomicReference<Wrapper<ChatSession>> captured = new AtomicReference<>();
        when(sessionMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return List.of();
        });

        service.listDeleted(9L);

        String sql = captured.get().getSqlSegment();
        assertTrue(sql.contains("user_id"), "回收站查询必须有 user_id 条件: " + sql);
        assertTrue(sql.contains("deleted_at"), "回收站查询必须仍然只看已删除: " + sql);
    }

    /**
     * 取别人的会话必须 404，而不是返回数据。
     *
     * <p>为什么是 404 而不是 403：403 等于回答「这条会话存在，只是不给你看」，
     * 攻击者据此可以逐个试 id 把整个系统的会话规模探出来。
     */
    @Test
    void 取他人会话抛404() {
        when(sessionMapper.selectById(5L)).thenReturn(session(5L, 100L));

        BizException ex = assertThrows(BizException.class, () -> service.require(200L, 5L));

        assertEquals(404, ex.getCode(), "越权访问应表现为「不存在」");
    }

    /** 自己的会话照常返回。 */
    @Test
    void 取自己的会话正常() {
        when(sessionMapper.selectById(5L)).thenReturn(session(5L, 100L));

        ChatSession got = service.require(100L, 5L);

        assertEquals(5L, got.getId());
    }

    /**
     * 无主会话（user_id 为 null）<b>对任何普通用户都不可见</b>。
     *
     * <p>这是升级路径上最重要的一条：历史数据的 user_id 是 NULL，
     * 若不显式判空，实现很容易写成「userId 与 session.userId 都不为 null 才拦」，
     * 于是所有老会话对所有人开放——看起来「数据没丢」，实际上全部泄漏。
     */
    @Test
    void 无主会话对普通用户不可见() {
        when(sessionMapper.selectById(5L)).thenReturn(session(5L, null));

        BizException ex = assertThrows(BizException.class, () -> service.require(100L, 5L));

        assertEquals(404, ex.getCode(), "无主会话不该被任何普通用户读到");
    }

    /** 已软删除的会话对详情接口仍表现为不存在（既有语义不能因为加了归属而改变）。 */
    @Test
    void 已软删除会话仍视为不存在() {
        ChatSession deleted = session(5L, 100L);
        deleted.setDeletedAt(LocalDateTime.now());
        when(sessionMapper.selectById(5L)).thenReturn(deleted);

        BizException ex = assertThrows(BizException.class, () -> service.require(100L, 5L));

        assertEquals(404, ex.getCode());
    }

    /** 新版 SessionVO 必须把归属人下发，后台才能显示「这条属于谁」。 */
    @Test
    void 视图带出归属人() {
        when(sessionMapper.selectById(5L)).thenReturn(session(5L, 42L));

        SessionVO vo = service.get(42L, 5L);

        assertEquals(42L, vo.getUserId());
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
