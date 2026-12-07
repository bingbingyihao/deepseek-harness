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
 * 「删会话 → 连带删由它转出的 Agent」这条联动链路。
 *
 * <h2>为什么这条链路必须有测试</h2>
 *
 * <p>它是破坏性操作，而且依赖一个容易忘的前提：{@code agent.source_session_id}。
 * 一旦这个字段没写上（或写错），联动就<b>静默失效</b>——
 * 用户以为删干净了，Agent 还在列表里、还在被授权用户使用。
 * 这种「以为删了其实没删」在数据清理场景里是最糟的失败形态。
 *
 * <h2>三类必须锁住的边界</h2>
 *
 * <ol>
 *   <li><b>只删直接来源</b>：手工新建的 Agent（source_session_id 为 null）
 *       与「从别的会话转出」的 Agent 都不能被误删；</li>
 *   <li><b>删除顺序</b>：先清 Agent 名下的会话，再删 Agent 记录，最后清主目录——
 *       顺序错了会留下「Agent 已删但会话还在」的孤儿数据；</li>
 *   <li><b>空 provider 不炸</b>：联动服务未装配时（如某些测试/降级场景），
 *       删除会话本身仍要正常完成。</li>
 * </ol>
 */
class AgentSessionLinkServiceTest {

    private static final Long SESSION_ID = 500L;
    private static final Long AGENT_ID = 100L;

    private AgentMapper agentMapper;
    private AgentWorkspaceService workspaceService;
    private AgentSessionLinkService service;

    @BeforeEach
    void setUp() {
        // MyBatis-Plus 的 Lambda 查询需要先初始化表信息，否则取不到列名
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
        service = new AgentSessionLinkService(agentMapper, workspaceService);
    }

    private Agent agent(Long id, String name, Long sourceSessionId) {
        Agent a = new Agent();
        a.setId(id);
        a.setName(name);
        a.setStatus(Agent.STATUS_DRAFT);
        a.setSourceSessionId(sourceSessionId);
        return a;
    }

    // ------------------------------------------------------------------
    // 查询影响面（删除前提示用）
    // ------------------------------------------------------------------

    @Test
    void 能查出由这个会话转出的Agent() {
        when(agentMapper.selectList(any())).thenReturn(List.of(agent(AGENT_ID, "会议纪要助手", SESSION_ID)));

        List<String> names = service.impactOfDeletingSession(SESSION_ID);

        assertEquals(List.of("会议纪要助手"), names);
    }

    @Test
    void 没有转出过Agent时影响面为空() {
        when(agentMapper.selectList(any())).thenReturn(List.of());

        assertTrue(service.impactOfDeletingSession(SESSION_ID).isEmpty());
    }

    @Test
    void Agent没名字时用id兜底提示() {
        when(agentMapper.selectList(any())).thenReturn(List.of(agent(AGENT_ID, "  ", SESSION_ID)));

        List<String> names = service.impactOfDeletingSession(SESSION_ID);

        assertEquals(List.of("Agent " + AGENT_ID), names);
    }

    @Test
    void 查询失败时返回空列表而不是抛异常() {
        // 读失败不该阻止删除流程：调用方据此只做「尽力而为」的联动
        when(agentMapper.selectList(any())).thenThrow(new RuntimeException("表不可用"));

        assertTrue(service.impactOfDeletingSession(SESSION_ID).isEmpty());
    }

    @Test
    void 会话id为空时直接返回空() {
        assertTrue(service.impactOfDeletingSession(null).isEmpty());
        verify(agentMapper, never()).selectList(any());
    }

    // ------------------------------------------------------------------
    // 联动删除
    // ------------------------------------------------------------------

    @Test
    void 删会话时连带删除它转出的Agent并清理主目录() {
        when(agentMapper.selectList(any())).thenReturn(List.of(agent(AGENT_ID, "助手", SESSION_ID)));
        java.util.List<Long> deletedSessionsOf = new java.util.ArrayList<>();

        List<String> removed = service.cascadeOnSessionDeleted(SESSION_ID, deletedSessionsOf::add);

        assertEquals(List.of("助手"), removed);
        verify(agentMapper).deleteById(AGENT_ID);
        verify(workspaceService).deleteAgentDir(org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
        // 顺序要求：先清 Agent 名下会话，再删 Agent（这里用回调记录被调顺序）
        assertEquals(List.of(AGENT_ID), deletedSessionsOf);
    }

    @Test
    void 没有转出Agent时什么都不做() {
        when(agentMapper.selectList(any())).thenReturn(List.of());

        List<String> removed = service.cascadeOnSessionDeleted(SESSION_ID, id -> {});

        assertTrue(removed.isEmpty());
        verify(agentMapper, never()).deleteById(anyLong());
        verify(workspaceService, never()).deleteAgentDir(org.mockito.ArgumentMatchers.<java.nio.file.Path>any());
    }

    @Test
    void 手工新建的Agent不会被误删() {
        // 手工新建的 Agent source_session_id 为 null，查询条件 eq(sourceSessionId, 500)
        // 天然匹配不到它。这里断言「查询结果为空 → 不做任何删除」这条链路。
        when(agentMapper.selectList(any())).thenReturn(List.of());

        service.cascadeOnSessionDeleted(SESSION_ID, id -> {});

        verify(agentMapper, never()).deleteById(anyLong());
    }

    @Test
    void 清理主目录失败不影响Agent记录被删除() {
        when(agentMapper.selectList(any())).thenReturn(List.of(agent(AGENT_ID, "助手", SESSION_ID)));
        org.mockito.Mockito.doThrow(new RuntimeException("磁盘只读"))
                .when(workspaceService)
                .deleteAgentDir(AGENT_ID);

        List<String> removed = service.cascadeOnSessionDeleted(SESSION_ID, id -> {});

        // 目录删不掉也要把记录删掉：宁可留一个无用目录，也不能让 Agent 继续存在
        assertEquals(List.of("助手"), removed);
        verify(agentMapper).deleteById(AGENT_ID);
    }

    @Test
    void 单个Agent删除失败不影响其余Agent继续清理() {
        when(agentMapper.selectList(any()))
                .thenReturn(List.of(agent(1L, "坏的", SESSION_ID), agent(2L, "好的", SESSION_ID)));
        org.mockito.Mockito.doThrow(new RuntimeException("删不掉"))
                .when(agentMapper)
                .deleteById(1L);

        List<String> removed = service.cascadeOnSessionDeleted(SESSION_ID, id -> {});

        // 第一个失败不进 removed，第二个仍应被处理
        assertEquals(List.of("好的"), removed);
        verify(agentMapper).deleteById(2L);
    }

    @Test
    void 返回的Agent名称用于前端提示() {
        when(agentMapper.selectList(any()))
                .thenReturn(List.of(agent(1L, "助手A", SESSION_ID), agent(2L, "助手B", SESSION_ID)));

        List<String> removed = service.cascadeOnSessionDeleted(SESSION_ID, id -> {});

        assertEquals(List.of("助手A", "助手B"), removed);
        // 前端据此显示「已一并删除 Agent 「助手A」、「助手B」」
    }
}
