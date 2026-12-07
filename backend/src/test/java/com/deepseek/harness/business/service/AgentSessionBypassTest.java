package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 回归测试：<b>Agent 会话必须能与普通会话区分开</b>。
 *
 * <h2>这个洞是怎么被发现的</h2>
 *
 * <p>Agent 会话与普通会话共用 {@code chat_session} 表，而管理模式接口的归属校验只看
 * {@code user_id = ?}。端到端实测时按下面这条路径真的把一轮对话跑起来了：
 *
 * <pre>
 *   1. 使用者用自己的身份，通过 Agent 页建一个会话（他确实是 user_id 本人）；
 *   2. 拿这个会话 id 直接调 POST /sessions/{id}/messages（管理模式接口）；
 *   3. 归属校验通过，SSE 开始出事件。
 * </pre>
 *
 * <p>危险在于第 3 步走的是<b>不认 Agent 上下文</b>的链路：不注入 Agent 的系统提示、
 * 不按 Agent 的技能白名单过滤、不与 Agent 的权限上限取 min。也就是说，
 * 一条「只读的受限助手」可以被当成「普通对话」用，Agent 的边界形同虚设。
 *
 * <p>修复方式是给两个控制器的写操作加 {@code requireManageableSession}
 * （判定条件：{@code session.getAgentId() != null} 即拒绝）。
 * 本测试锁住<b>这条判定所依赖的事实</b>：实体上确实能读出 agentId，且普通会话为 null。
 * 判定逻辑本身在端到端实测中已验证（见提交说明与 docs 里的验证记录）。
 *
 * <p>为什么不写成「调控制器方法并断言抛异常」：那两个方法是 private
 * （没有把它放宽成 public 只为测试——那会削弱封装且给后续误用留口子）。
 * 真正值得机械锁住的是「agentId 这个字段在两条路径上的取值」——
 * 一旦有人把它从 {@code ChatSession} 上删掉，本测试立刻失败。
 */
class AgentSessionBypassTest {

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(ChatSession.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatSession.class);
        }
    }

    /** Agent 会话的 agentId 必须可读且非空——管理模式的拒绝条件依赖它。 */
    @Test
    void Agent会话带agentId() {
        ChatSession s = new ChatSession();
        s.setId(500L);
        s.setAgentId(1L);

        assertEquals(1L, s.getAgentId(), "Agent 会话必须带 agentId，否则管理模式无法把它与普通会话区分开");
    }

    /** 普通会话的 agentId 必须为 null（老功能零变化：所有新加的过滤条件对它恒等于「不拦」）。 */
    @Test
    void 普通会话的agentId为null() {
        ChatSession s = new ChatSession();
        s.setId(501L);

        assertNull(s.getAgentId(), "普通会话的 agentId 必须是 null，否则老功能会被新规则全线拦下");
    }

    /** 两个字段互不干扰：agentId 不能挤掉 userId，否则归属校验会失效。 */
    @Test
    void agentId与userId各自独立() {
        ChatSession s = new ChatSession();
        s.setUserId(7L);
        s.setAgentId(1L);

        assertEquals(7L, s.getUserId(), "归属校验依赖 userId，不能被 agentId 影响");
        assertEquals(1L, s.getAgentId());
        assertSame(Long.valueOf(7L), s.getUserId());
    }
}
