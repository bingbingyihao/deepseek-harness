package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.AgentGrantMapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.common.BizException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Agent 访问控制的越权回归测试。
 *
 * <h2>为什么这些用例必须存在</h2>
 *
 * <p>Agent 的隔离比「会话隔离」更容易做漏，因为它有<b>两个维度</b>：
 * 用户维度（谁的 Agent / 谁的对话）与状态维度（发布态才可用）。
 * 任缺一个都能被利用：
 *
 * <ul>
 *   <li>只判授权不判状态 → 下架后还能继续开新对话；</li>
 *   <li>只判状态不判授权 → 任何登录用户只要猜到 agent id 就能用别人发布的 Agent；</li>
 *   <li>会话只判 user_id → 同一 Agent 发布给多人时，A 能读 B 的对话；</li>
 *   <li>会话只判 agent_id → 用户在管理模式的会话可能被「顺着 agent 路径」打开。</li>
 * </ul>
 *
 * <p>因此下面每个风险点都有一对正反用例。<b>这些用例的价值全在「拿别人的 id」
 * 那几行</b>——界面上永远看不出来，只有直接构造请求才暴露。
 */
class AgentAccessTest {

    private static final Long OWNER = 1L;
    private static final Long ALICE = 7L;
    private static final Long BOB = 8L;
    private static final Long AGENT_ID = 100L;

    private AgentMapper agentMapper;
    private AgentGrantMapper grantMapper;
    private AgentService agentService;
    private AgentAccessService access;

    @BeforeEach
    void setUp() {
        // MyBatis-Plus 的 Lambda 查询需要先初始化表信息，否则取不到列名
        if (TableInfoHelper.getTableInfo(Agent.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
        }
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
        agentMapper = mock(AgentMapper.class);
        grantMapper = mock(AgentGrantMapper.class);
        // 本组用例只覆盖访问控制，SkillService / SessionService / ConfigService 都不参与，
        // 一律给 mock（构造参数变多时只需改这一行）
        agentService = new AgentService(
                agentMapper,
                grantMapper,
                mock(SkillService.class),
                mock(AgentWorkspaceService.class), // AgentWorkspaceService：主目录初始化，测试里用 mock 即可
                mock(SessionService.class),
                mock(ConfigService.class));
        access = new AgentAccessService(agentMapper, grantMapper, agentService);
    }

    private Agent agent(long id, Long ownerId, String status) {
        Agent a = new Agent();
        a.setId(id);
        a.setUserId(ownerId);
        a.setName("测试 Agent " + id);
        a.setStatus(status);
        a.setPermission(Permissions.READ_ONLY);
        return a;
    }

    private ChatSession session(Long agentId, Long ownerId) {
        ChatSession s = new ChatSession();
        s.setId(500L);
        s.setAgentId(agentId);
        s.setUserId(ownerId);
        s.setUuid("uuid");
        return s;
    }

    // ------------------------------------------------------------------
    // 1. 打开入口：状态 + 授权
    // ------------------------------------------------------------------

    /** 未授权用户拿 id 直接访问已发布 Agent → 404（不是 403，403 会泄漏存在性）。 */
    @Test
    void 未授权的用户不能打开已发布Agent() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_PUBLISHED));
        when(grantMapper.selectCount(any(Wrapper.class))).thenReturn(0L);

        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID));
        assertEquals(404, e.getCode(), "未授权必须有 404 —— 403 等于承认这个 Agent 存在");
    }

    /** 已授权但 Agent 是草稿 → 也不能用：状态是独立的一道门。 */
    @Test
    void 草稿态即使有授权也不能打开() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_DRAFT));
        when(grantMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID));
        assertEquals(404, e.getCode());
    }

    /** 已下架同理：授权行还留着，但状态不允许开新对话。 */
    @Test
    void 已下架即使有授权也不能打开() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_ARCHIVED));
        when(grantMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID));
        assertEquals(404, e.getCode());
    }

    /** 创建者可以打开自己的草稿（预览效果是合理需求），但仅限于自己。 */
    @Test
    void 创建者可以打开自己的草稿() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_DRAFT));

        Agent got = access.requireUsable(OWNER, AGENT_ID);
        assertEquals(AGENT_ID, got.getId());
        // 创建者路径不该去查授权表（省一次查询，也说明「状态被 owner 例外短路了」）
        verify(grantMapper, never()).selectCount(any(Wrapper.class));
    }

    /** 已授权 + 已发布 → 放行。这是唯一的「正常路径」，必须有一条正向用例守着。 */
    @Test
    void 已授权且已发布可以打开() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_PUBLISHED));
        when(grantMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        Agent got = access.requireUsable(ALICE, AGENT_ID);
        assertEquals(AGENT_ID, got.getId());
    }

    /** 没有登录身份时 fail-closed，不能退化成「不过滤」。 */
    @Test
    void 未登录不能打开任何Agent() {
        BizException e = assertThrows(BizException.class, () -> access.requireUsable(null, AGENT_ID));
        assertEquals(401, e.getCode());
    }

    // ------------------------------------------------------------------
    // 2. 会话归属：agent_id 与 user_id 双重校验
    // ------------------------------------------------------------------

    /** 同一 Agent 发布给多人时，A 不能拿会话 id 读 B 的对话。 */
    @Test
    void 同Agent下不能读别人的会话() {
        ChatSession bobs = session(AGENT_ID, BOB);

        BizException e = assertThrows(BizException.class, () -> access.requireSession(ALICE, AGENT_ID, bobs));
        assertEquals(404, e.getCode(), "同一个 Agent 的不同使用者之间也必须隔离");
    }

    /** 用户自己的会话，但如果它属于另一个 Agent，也不能顺着这个 Agent 的路径打开。 */
    @Test
    void 别的Agent的会话不能从这个Agent打开() {
        ChatSession other = session(999L, ALICE);

        BizException e = assertThrows(BizException.class, () -> access.requireSession(ALICE, AGENT_ID, other));
        assertEquals(404, e.getCode(), "会话必须既属于这个 Agent 又属于这个用户");
    }

    /** 管理模式的普通会话（agent_id 为 null）不能被 Agent 路径打开。 */
    @Test
    void 管理模式的会话不能从Agent路径打开() {
        ChatSession plain = session(null, ALICE);

        BizException e = assertThrows(BizException.class, () -> access.requireSession(ALICE, AGENT_ID, plain));
        assertEquals(404, e.getCode());
    }

    /** 正常路径：自己的、属于这个 Agent 的会话 → 放行。 */
    @Test
    void 自己的本Agent会话可以访问() {
        access.requireSession(ALICE, AGENT_ID, session(AGENT_ID, ALICE));
    }

    /** 未登录时 fail-closed。 */
    @Test
    void 未登录不能访问任何会话() {
        BizException e =
                assertThrows(BizException.class, () -> access.requireSession(null, AGENT_ID, session(AGENT_ID, ALICE)));
        assertEquals(401, e.getCode());
    }

    // ------------------------------------------------------------------
    // 3. 权限取 min
    // ------------------------------------------------------------------

    /** Agent 更严时取 Agent 的。 */
    @Test
    void 权限取更严的一方_Agent更严() {
        assertEquals(Permissions.READ_ONLY, access.effectivePermission(Permissions.READ_ONLY, Permissions.ALLOW_ALL));
    }

    /** 使用者更严时取使用者的（发布一个宽权限 Agent 不能抬高使用者的权限）。 */
    @Test
    void 权限取更严的一方_使用者更严() {
        assertEquals(Permissions.FORBIDDEN, access.effectivePermission(Permissions.ALLOW_ALL, Permissions.FORBIDDEN));
    }

    /** 相等时保持原值。 */
    @Test
    void 权限相同时保持原值() {
        assertEquals(Permissions.ASK, access.effectivePermission(Permissions.ASK, Permissions.ASK));
    }

    /** 任一侧非法 → 禁止（fail-closed），绝不回落成「全部允许」。 */
    @Test
    void 权限取值非法时按禁止处理() {
        assertEquals(Permissions.FORBIDDEN, access.effectivePermission("乱填", Permissions.ALLOW_ALL));
        assertEquals(Permissions.FORBIDDEN, access.effectivePermission(Permissions.ALLOW_ALL, null));
    }

    // ------------------------------------------------------------------
    // 4. AgentService 的编辑权限
    // ------------------------------------------------------------------

    /** 普通用户改别人的 Agent → 404，且不写库。 */
    @Test
    void 改别人的Agent返回404且不写库() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_DRAFT));

        BizException e = assertThrows(BizException.class, () -> agentService.requireForEdit(ALICE, false, AGENT_ID));
        assertEquals(404, e.getCode());
        verify(agentMapper, never()).updateById(any(Agent.class));
    }

    /** 管理员可以改别人的 Agent（发布/排障需要）。 */
    @Test
    void 管理员可以改别人的Agent() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(AGENT_ID, OWNER, Agent.STATUS_DRAFT));

        Agent got = agentService.requireForEdit(ALICE, true, AGENT_ID);
        assertEquals(AGENT_ID, got.getId());
    }

    // ------------------------------------------------------------------
    // 5. 列表过滤真的拼进了 SQL
    // ------------------------------------------------------------------

    /** 「我能用的」列表必须限定已发布 + 授权，而不是查全表再在内存里滤。 */
    @Test
    @SuppressWarnings("unchecked")
    void 可用列表查询限定发布态() {
        when(grantMapper.selectList(any(Wrapper.class))).thenReturn(java.util.List.of());
        when(agentMapper.selectList(any(Wrapper.class))).thenReturn(java.util.List.of());

        access.listUsable(ALICE);

        ArgumentCaptor<Wrapper<Agent>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(agentMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment().toUpperCase();
        assertTrue(sql.contains("STATUS"), "可用列表必须限定状态，实际 SQL=" + sql);
        assertFalse(sql.contains("STATUS = 'DRAFT'"), "可用列表不该包含草稿");
    }
}
