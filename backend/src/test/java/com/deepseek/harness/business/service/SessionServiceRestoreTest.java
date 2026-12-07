package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import java.time.LocalDateTime;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 「从最近删除恢复」必须真的把 {@code deleted_at} 写回 NULL。
 *
 * <p>为什么值得单测：这条链路曾在最直觉的写法上静默失败——用 {@code updateById} 把
 * {@code deletedAt} 置空，而 MyBatis-Plus 默认字段策略是 {@code NOT_NULL}，生成的 SET 子句
 * 里每个字段都包着 {@code <if test="xx != null">}，值为 null 的字段被整段跳过。
 * 最终发出的 UPDATE <b>根本不含 deleted_at 列</b>，恢复变成一次空写。
 *
 * <p>这种 bug 单看代码几乎不可见（"我把字段设成 null 了，也 update 了，怎么会不生效？"），
 * 而且失败是无声的：后端不报错、前端提示"已恢复"、UI 还把该行从列表里抹掉了，
 * 直到用户下次打开回收站才发现它又回来了。因此必须断言「生成的 SQL 里确实有这一列」，
 * 而不是只断言方法被调用过——后者对这种缺陷完全无效。
 */
class SessionServiceRestoreTest {

    private SessionMapper sessionMapper;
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

    private ChatSession deletedSession() {
        ChatSession s = new ChatSession();
        s.setId(9L);
        s.setUuid("uuid-9");
        s.setTitle("被误删的会话");
        s.setDeletedAt(LocalDateTime.now().minusHours(1));
        s.setCreatedAt(LocalDateTime.now().minusDays(1));
        s.setUpdatedAt(LocalDateTime.now().minusHours(1));
        return s;
    }

    /**
     * 恢复必须发出「显式把 deleted_at 置 NULL」的 UPDATE。
     *
     * <p>断言的是 SQL 片段本身：只要哪天有人把它改回 {@code updateById}，
     * {@code mybatis-plus} 就会把这个字段整段跳过，{@code getSqlSet()} 里不再出现
     * {@code deleted_at}，本测试立刻变红——这正是要钉住的行为。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 恢复要生成包含deleted_at的更新语句() {
        when(sessionMapper.selectById(9L)).thenReturn(deletedSession());
        when(sessionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        SessionVO vo = service.restore(9L);

        assertNotNull(vo, "恢复成功应返回会话视图");
        assertEquals(9L, vo.getId(), "应返回被恢复的那个会话");

        ArgumentCaptor<Wrapper<ChatSession>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(sessionMapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<ChatSession> wrapper = (LambdaUpdateWrapper<ChatSession>) captor.getValue();

        String sqlSet = wrapper.getSqlSet();
        assertNotNull(sqlSet, "更新语句必须有 SET 子句");
        assertTrue(sqlSet.contains("deleted_at"), "SET 子句必须显式包含 deleted_at（否则恢复是空写）: " + sqlSet);
        assertTrue(
                wrapper.getParamNameValuePairs().containsValue(null),
                "deleted_at 的绑定值必须是 null（这才是「恢复」）: " + wrapper.getParamNameValuePairs());
    }
    /** 已经恢复过的会话（deleted_at 已为 null）应幂等返回，不再发 UPDATE。 */
    @Test
    @SuppressWarnings("unchecked")
    void 重复恢复不重复写库() {
        ChatSession live = deletedSession();
        live.setDeletedAt(null);
        when(sessionMapper.selectById(9L)).thenReturn(live);

        service.restore(9L);

        verify(sessionMapper, org.mockito.Mockito.never()).update(any(), any(Wrapper.class));
    }

    /** 会话不存在时如实报 404，而不是静默成功。 */
    @Test
    void 会话不存在时报404() {
        when(sessionMapper.selectById(9L)).thenReturn(null);

        var ex = org.junit.jupiter.api.Assertions.assertThrows(
                com.deepseek.harness.common.BizException.class, () -> service.restore(9L));
        assertEquals(404, ex.getCode());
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
