package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.AgentGrantMapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.common.BizException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 「把一个已有会话转成我的 Agent」的用例。
 *
 * <h2>这条路径为什么需要单独的用例</h2>
 *
 * <p>它是普通用户<b>唯一</b>能主动创建 Agent 的入口（其余创建能力在 admin 前缀下）。
 * 三个风险点在这里交汇，且都会「看起来正常」：
 *
 * <ol>
 *   <li><b>拿别人的会话 id 来转</b>：会话归属校验漏了就等于「读别人的对话内容」，
 *       因为创建时会用会话标题当名称——标题常常就是用户问的第一个问题；</li>
 *   <li><b>从一个 Agent 会话再转</b>：会形成套娃，且新 Agent 的权限会被上游 Agent 反过来影响；</li>
 *   <li><b>转出来的 Agent 权限被抬高</b>：会话的权限必须原样带过去，不能因为「是我自己转的」
 *       就放宽到「全部允许」。</li>
 * </ol>
 *
 * <p>因此下面每个风险点都有正反用例，且<u>负向用例同时断言「没有写库」</u>——
 * 只断言抛异常是不够的：先 insert 再抛，数据已经脏了。
 */
class AgentCreateFromSessionTest {

    private static final Long ALICE = 7L;
    private static final Long BOB = 8L;
    private static final Long SESSION_ID = 500L;

    private AgentMapper agentMapper;
    private AgentGrantMapper grantMapper;
    private SessionService sessionService;
    private ConfigService configService;
    private AgentService agentService;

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
        sessionService = mock(SessionService.class);
        configService = mock(ConfigService.class);
        agentService = new AgentService(
                agentMapper,
                grantMapper,
                mock(SkillService.class),
                mock(AgentWorkspaceService.class),
                sessionService,
                configService);
    }

    /** 造一条会话（默认属于 ALICE、是普通的管理模式会话）。 */
    private ChatSession session(Long ownerId) {
        ChatSession s = new ChatSession();
        s.setId(SESSION_ID);
        s.setUserId(ownerId);
        s.setTitle("帮我整理每周会议纪要");
        s.setAgentId(null);
        return s;
    }

    /** 给 configService 一个可用的全局配置（ConfigVO 是全参构造，按位置穿）。 */
    private void stubConfig(String permission, String model) {
        ConfigVO vo = new ConfigVO(model, null, permission, null, null, null, null);
        when(configService.get(any())).thenReturn(vo);
    }

    // ------------------------------------------------------------------
    // 正向：能转、且字段来源正确
    // ------------------------------------------------------------------

    @Test
    void 自己的会话可以转成草稿态Agent并用会话标题做名称() {
        when(sessionService.findSession(SESSION_ID)).thenReturn(session(ALICE));
        stubConfig(Permissions.ASK, "deepseek-chat");

        AgentVO vo = agentService.createFromSession(ALICE, SESSION_ID, null);

        // 名称回落链：没传名称 → 用会话标题
        assertEquals("帮我整理每周会议纪要", vo.getName());
        // 一定是草稿：草稿只有创建者能打开，这正是「自己先用用看」的状态
        assertEquals(Agent.STATUS_DRAFT, vo.getStatus());
        assertEquals(ALICE, vo.getUserId());
        // 权限与模型从会话/配置推导出来，而不是被默认成某个更宽的值
        assertEquals(Permissions.ASK, vo.getPermission());
        assertEquals("deepseek-chat", vo.getDefaultModel());
    }

    @Test
    void 显式传入的名称优先于会话标题() {
        when(sessionService.findSession(SESSION_ID)).thenReturn(session(ALICE));
        stubConfig(Permissions.READ_ONLY, null);

        AgentVO vo = agentService.createFromSession(ALICE, SESSION_ID, "会议纪要助手");

        assertEquals("会议纪要助手", vo.getName());
    }

    @Test
    void 会话标题过长时按上限截断() {
        ChatSession s = session(ALICE);
        // 一句超长提问：用户不会用这么长的名字，但它确实可能成为标题
        s.setTitle("请".repeat(200));
        when(sessionService.findSession(SESSION_ID)).thenReturn(s);
        stubConfig(Permissions.READ_ONLY, null);

        AgentVO vo = agentService.createFromSession(ALICE, SESSION_ID, null);

        assertEquals(60, vo.getName().length());
    }

    @Test
    void 会话有级覆盖权限时优先于全局配置() {
        ChatSession s = session(ALICE);
        s.setPermission(Permissions.READ_ONLY);
        when(sessionService.findSession(SESSION_ID)).thenReturn(s);
        // 全局是「全部允许」，但这条会话被单独收窄成只读
        stubConfig(Permissions.ALLOW_ALL, "m");

        AgentVO vo = agentService.createFromSession(ALICE, SESSION_ID, null);

        // 必须带走过去生效的那一档（更严的），否则转出来的 Agent 反而更能干
        assertEquals(Permissions.READ_ONLY, vo.getPermission());
    }

    @Test
    void 会话没有标题时回落到默认名称() {
        ChatSession s = session(ALICE);
        s.setTitle("");
        when(sessionService.findSession(SESSION_ID)).thenReturn(s);
        stubConfig(Permissions.READ_ONLY, null);

        assertEquals(
                "我的 Agent",
                agentService.createFromSession(ALICE, SESSION_ID, null).getName());
    }

    @Test
    void 读不到全局配置时按只读兜底且模型留空() {
        when(sessionService.findSession(SESSION_ID)).thenReturn(session(ALICE));
        // 配置读取直接抛异常：模拟配置损坏
        when(configService.get(any())).thenThrow(new IllegalStateException("boom"));

        AgentVO vo = agentService.createFromSession(ALICE, SESSION_ID, null);

        assertEquals(Permissions.READ_ONLY, vo.getPermission());
        // 模型不猜：留空表示跟随使用者当前提供商
        assertNull(vo.getDefaultModel());
    }

    // ------------------------------------------------------------------
    // 负向：越权与非法入参
    // ------------------------------------------------------------------

    @Test
    void 别人的会话不能转且不写库() {
        when(sessionService.findSession(SESSION_ID)).thenReturn(session(BOB));

        BizException e =
                assertThrows(BizException.class, () -> agentService.createFromSession(ALICE, SESSION_ID, null));

        // 404 而不是 403：403 等于承认「这条会话存在，只是不是你的」
        assertEquals(404, e.getCode());
        // 关键断言：抛异常之前不能已经 insert 过
        verify(agentMapper, never()).insert(any(Agent.class));
    }

    @Test
    void 不存在的会话返回404而不是500() {
        when(sessionService.findSession(SESSION_ID)).thenReturn(null);

        BizException e =
                assertThrows(BizException.class, () -> agentService.createFromSession(ALICE, SESSION_ID, null));

        assertEquals(404, e.getCode());
        verify(agentMapper, never()).insert(any(Agent.class));
    }

    @Test
    void Agent会话不能再转成新Agent且不写库() {
        ChatSession s = session(ALICE);
        s.setAgentId(999L);
        when(sessionService.findSession(SESSION_ID)).thenReturn(s);

        BizException e =
                assertThrows(BizException.class, () -> agentService.createFromSession(ALICE, SESSION_ID, null));

        assertEquals(400, e.getCode());
        verify(agentMapper, never()).insert(any(Agent.class));
    }

    @Test
    void 未登录不能转() {
        BizException e = assertThrows(BizException.class, () -> agentService.createFromSession(null, SESSION_ID, null));

        assertEquals(401, e.getCode());
        // 没有登录身份时连会话都不该去查
        verify(sessionService, never()).findSession(any());
        verify(agentMapper, never()).insert(any(Agent.class));
    }

    @Test
    void 缺少会话id时报400() {
        BizException e = assertThrows(BizException.class, () -> agentService.createFromSession(ALICE, null, null));

        assertEquals(400, e.getCode());
        verify(agentMapper, never()).insert(any(Agent.class));
    }

    @Test
    void 落库的Agent归属由登录态决定而不是会话() {
        // 会话属于 ALICE，但由 ALICE 自己转：归属应当就是 ALICE
        when(sessionService.findSession(SESSION_ID)).thenReturn(session(ALICE));
        stubConfig(Permissions.READ_ONLY, null);

        agentService.createFromSession(ALICE, SESSION_ID, null);

        ArgumentCaptor<Agent> captor = ArgumentCaptor.forClass(Agent.class);
        verify(agentMapper).insert(captor.capture());
        Agent inserted = captor.getValue();
        assertEquals(ALICE, inserted.getUserId());
        // 转出来的 Agent 默认不带技能与提示词：不猜，留给用户自己填
        assertNull(inserted.getAllowedSkills());
        assertNull(inserted.getSystemPrompt());
    }
}
