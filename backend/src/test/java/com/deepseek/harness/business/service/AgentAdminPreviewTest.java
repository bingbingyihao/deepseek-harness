package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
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

/**
 * 「管理员预览 / 体验 Agent」的越权边界。
 *
 * <h2>为什么这条路径需要单独锁住</h2>
 *
 * <p>为了让管理员能在后台点「体验」看运行效果，我在 {@code requireUsable} 上
 * 开了第三个参数 {@code isAdmin}，把「必须是发布态 + 有授权」这两道门放宽了。
 * 放宽权限的改动最容易变成越权，因此必须明确锁死它<b>放宽到什么程度</b>：
 *
 * <ol>
 *   <li><b>能打开</b>别人的草稿与已下架 Agent —— 这是功能本身；</li>
 *   <li><b>不能</b>因此变成「任何登录用户都能打开草稿」——
 *       非管理员走同一条路径必须仍然 404；</li>
 *   <li><b>不能</b>越界读别人的会话 —— 会话归属判据（user_id）不受这条豁免影响。</li>
 * </ol>
 *
 * <p>下面每个用例都对应上面一条。第 2、3 条是负向用例，
 * 它们才是真正防止「为了一处预览把整个权限体系拆掉」的护栏。
 */
class AgentAdminPreviewTest {

    private static final Long OWNER = 1L;
    private static final Long ADMIN = 2L;
    private static final Long ALICE = 7L;
    private static final Long AGENT_ID = 100L;

    private AgentMapper agentMapper;
    private AgentGrantMapper grantMapper;
    private AgentAccessService access;

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(Agent.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
        }
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
        agentMapper = mock(AgentMapper.class);
        grantMapper = mock(AgentGrantMapper.class);
        AgentService agentService = new AgentService(
                agentMapper,
                grantMapper,
                mock(SkillService.class),
                mock(AgentWorkspaceService.class), // AgentWorkspaceService：主目录初始化，测试里用 mock 即可
                mock(SessionService.class),
                mock(ConfigService.class));
        access = new AgentAccessService(agentMapper, grantMapper, agentService);
    }

    private Agent agent(Long ownerId, String status) {
        Agent a = new Agent();
        a.setId(AGENT_ID);
        a.setUserId(ownerId);
        a.setName("测试 Agent");
        a.setStatus(status);
        a.setPermission(Permissions.READ_ONLY);
        return a;
    }

    // ------------------------------------------------------------------
    // 1. 正向：管理员能打开别人的草稿 / 已下架
    // ------------------------------------------------------------------

    @Test
    void 管理员可以打开别人创建的草稿Agent() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_DRAFT));

        Agent got = access.requireUsable(ADMIN, AGENT_ID, true);

        assertEquals(AGENT_ID, got.getId());
    }

    @Test
    void 管理员可以打开别人创建的已下架Agent() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_ARCHIVED));

        Agent got = access.requireUsable(ADMIN, AGENT_ID, true);

        assertEquals(AGENT_ID, got.getId());
    }

    @Test
    void 创建者本人不需要管理员身份也能打开自己的草稿() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_DRAFT));

        // isAdmin=false，靠「创建者例外」通过
        Agent got = access.requireUsable(OWNER, AGENT_ID, false);

        assertEquals(AGENT_ID, got.getId());
    }

    // ------------------------------------------------------------------
    // 2. 负向：非管理员绝不能因为这个重载而看到草稿
    // ------------------------------------------------------------------

    @Test
    void 非管理员打开别人的草稿仍然404() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_DRAFT));

        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID, false));

        // 404 而不是 403：403 等于承认「这个 Agent 存在，只是不给你用」
        assertEquals(404, e.getCode());
    }

    @Test
    void 非管理员打开别人已下架的Agent仍然404() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_ARCHIVED));

        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID, false));

        assertEquals(404, e.getCode());
    }

    @Test
    void 未登录时即使声称是管理员也拒绝() {
        // userId 为 null 时 isAdmin 参数不应该有任何作用：没有登录身份就没有一切
        BizException e = assertThrows(BizException.class, () -> access.requireUsable(null, AGENT_ID, true));

        assertEquals(401, e.getCode());
    }

    // ------------------------------------------------------------------
    // 3. 负向：预览豁免不影响会话归属
    // ------------------------------------------------------------------

    @Test
    void 管理员也不能读别人名下的会话() {
        ChatSession othersSession = new ChatSession();
        othersSession.setId(500L);
        othersSession.setUserId(ALICE); // 属于 ALICE
        othersSession.setAgentId(AGENT_ID);

        // requireSession 只判 agent_id + user_id，没有 isAdmin 重载——这正是设计意图：
        // 管理员能「体验」，但看不到被授权用户聊了什么（内容排查请走后台审计）。
        BizException e = assertThrows(BizException.class, () -> access.requireSession(ADMIN, AGENT_ID, othersSession));

        assertEquals(404, e.getCode());
    }

    @Test
    void 会话属于自己且属于该Agent时通过() {
        ChatSession mine = new ChatSession();
        mine.setId(501L);
        mine.setUserId(ADMIN);
        mine.setAgentId(AGENT_ID);

        // 不抛即通过
        access.requireSession(ADMIN, AGENT_ID, mine);
    }

    @Test
    void 会话的agentId不匹配时拒绝() {
        ChatSession mismatched = new ChatSession();
        mismatched.setId(502L);
        mismatched.setUserId(ADMIN);
        mismatched.setAgentId(999L); // 不是这个 Agent 的会话

        BizException e = assertThrows(BizException.class, () -> access.requireSession(ADMIN, AGENT_ID, mismatched));

        assertEquals(404, e.getCode());
    }

    // ------------------------------------------------------------------
    // 4. 兼容：两参重载的行为与之前完全一致
    // ------------------------------------------------------------------

    @Test
    void 两参重载等价于非管理员() {
        when(agentMapper.selectById(AGENT_ID)).thenReturn(agent(OWNER, Agent.STATUS_DRAFT));

        // 老调用点（不传 isAdmin）必须保持原有语义：非创建者打不开草稿
        BizException e = assertThrows(BizException.class, () -> access.requireUsable(ALICE, AGENT_ID));

        assertEquals(404, e.getCode());
    }

    @Test
    void isOwner只认创建者不认管理员() {
        Agent a = agent(OWNER, Agent.STATUS_DRAFT);

        assertTrue(access.isOwner(OWNER, a));
        // 关键：管理员不是「所有者」。isOwner 被 prepareSend / getSession 用来判
        // 「草稿态能不能继续对话」，若它把管理员也算进去，那些地方就绕过了 isAdmin 参数，
        // 变成「任何调用点都自动给管理员特权」——那是不可接受的隐式行为。
        assertFalse(access.isOwner(ADMIN, a));
    }
}
