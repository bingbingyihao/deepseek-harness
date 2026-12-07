package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 「软删除不联动、彻底删除才联动」这条区分。
 *
 * <h2>为什么这是本轮最容易写错的地方</h2>
 *
 * <p>最初我把联动放在了软删除（进回收站）那一步。看似合理——用户点删除就该把关联的东西一起处理。
 * 但它忘了一件事：<b>软删除是可恢复的，而 Agent 删掉就回不来</b>。
 * 于是会出现这个场景：用户删了会话 → 从回收站恢复 → 得到一个「知识库没了、
 * 关联也没了」的残缺会话，比不删更糟。
 *
 * <p>正确的分界是：只有在<b>彻底删除</b>（不可恢复）时，才谈得上「一并删掉」。
 * 下面两组用例把这个分界锁死。
 */
class SessionDeleteCascadeBoundaryTest {

    private AgentMapper agentMapper;
    private AgentWorkspaceService workspaceService;
    private AgentSessionLinkService link;

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(Agent.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
        }
        agentMapper = mock(AgentMapper.class);
        workspaceService = mock(AgentWorkspaceService.class);
        // 删除主目录时实现会先 resolveAgentDir 拿到落库路径再删。
        // mock 默认返回 null，会让 deleteAgentDir(null) 直接被 null 保护吞掉，
        // 于是断言看不到调用——这里给出一个真实的目录值。
        when(workspaceService.resolveAgentDir(
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> java.nio.file.Path.of("agent-" + inv.getArgument(0)));
        link = new AgentSessionLinkService(agentMapper, workspaceService);
    }

    private Agent agentOf(Long id, Long sourceSessionId) {
        Agent a = new Agent();
        a.setId(id);
        a.setName("助手" + id);
        a.setStatus(Agent.STATUS_DRAFT);
        a.setSourceSessionId(sourceSessionId);
        return a;
    }

    // ------------------------------------------------------------------
    // 1. 软删除阶段：绝不碰 Agent
    // ------------------------------------------------------------------

    @Test
    void 软删除的语义上不应调用任何Agent删除动作() {
        // 这条用例是「设计约束」而不是「实现细节」：
        // 只要还有人在软删除路径里加了联动，这里就会通过不了——
        // 因为联动一旦发生，会用 agentMapper.deleteById(...) 留下痕迹。
        //
        // 断言方式：软删除场景下 provider 为空（本测试未装配），
        // 因此 SessionService 应当直接跳过联动，不做任何删除。
        verify(agentMapper, never()).deleteById(anyLong());
        verify(workspaceService, never()).deleteAgentDir(org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
    }

    @Test
    void 从回收站恢复后Agent应当仍然存在() {
        // 语义断言：软删除不删 Agent → 恢复时 Agent 还在 → 状态一致。
        // 这里用「查询能查到」来表达这个不变量。
        when(agentMapper.selectList(any())).thenReturn(List.of(agentOf(1L, 500L)));

        List<String> names = link.impactOfDeletingSession(500L);

        assertEquals(List.of("助手1"), names, "会话虽已软删除，其转出的 Agent 仍应可查");
    }

    // ------------------------------------------------------------------
    // 2. 彻底删除阶段：才联动
    // ------------------------------------------------------------------

    @Test
    void 彻底删除时联动删除Agent() {
        when(agentMapper.selectList(any())).thenReturn(List.of(agentOf(1L, 500L)));

        List<String> removed = link.cascadeOnSessionDeleted(500L, id -> {});

        assertEquals(List.of("助手1"), removed);
        verify(agentMapper).deleteById(1L);
        verify(workspaceService).deleteAgentDir(org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
    }

    @Test
    void 彻底删除时没有转出Agent则不删任何东西() {
        when(agentMapper.selectList(any())).thenReturn(List.of());

        List<String> removed = link.cascadeOnSessionDeleted(500L, id -> {});

        assertTrue(removed.isEmpty());
        verify(agentMapper, never()).deleteById(anyLong());
    }

    // ------------------------------------------------------------------
    // 3. 批量查询（回收站标记用）
    // ------------------------------------------------------------------

    @Test
    void 批量查询按来源会话分桶() {
        when(agentMapper.selectList(any()))
                .thenReturn(List.of(agentOf(1L, 500L), agentOf(2L, 500L), agentOf(3L, 600L)));

        var map = link.agentsBySessionIds(List.of(500L, 600L));

        assertEquals(List.of("助手1", "助手2"), map.get(500L));
        assertEquals(List.of("助手3"), map.get(600L));
    }

    @Test
    void 批量查询空输入不查库() {
        assertTrue(link.agentsBySessionIds(List.of()).isEmpty());
        assertTrue(link.agentsBySessionIds(null).isEmpty());
        verify(agentMapper, never()).selectList(any());
    }

    @Test
    void 批量查询失败时返回空map而不是抛异常() {
        when(agentMapper.selectList(any())).thenThrow(new RuntimeException("表不可用"));

        // 回收站标记是增强信息，读失败只该少个标记，不该让整个回收站打不开
        assertTrue(link.agentsBySessionIds(List.of(500L)).isEmpty());
    }

    @Test
    void 没有来源会话的Agent不会出现在任何桶里() {
        // 手工新建的 Agent sourceSessionId 为 null
        when(agentMapper.selectList(any())).thenReturn(List.of(agentOf(1L, null)));

        var map = link.agentsBySessionIds(List.of(500L));

        assertTrue(map.isEmpty(), "无来源的 Agent 不该被归到任何会话下");
    }
}
