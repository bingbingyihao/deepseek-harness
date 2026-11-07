package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * 调度决策的解析容错。
 *
 * <p>为什么值得单测：这段逻辑消费的是**模型的自由输出**，而它决定「派给谁、派什么活」。
 * 真实模型经常把 JSON 包在代码块里、前后加解释、或者干脆漏字段。
 * 每一种情况的处理方式都必须是确定的，否则线上会表现成「项目卡住不动、还看不到原因」。
 */
class TeamCoordinatorDecisionTest {

    private final TeamCoordinator coordinator =
            new TeamCoordinator(null, null, null, null, null, null, null, null, null, new ObjectMapper());
    /** 标准 JSON：字段全部正确解析。 */
    @Test
    void 解析标准决策() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"thought\":\"需要先理清需求\",\"speak\":\"我先让需求收集师和你对一遍\","
                        + "\"action\":\"assign\",\"role\":\"requirement_collector\","
                        + "\"instruction\":\"整理需求清单\",\"stage\":\"requirement\"}");
        assertEquals("assign", decision.action());
        assertEquals("requirement_collector", decision.roleKey());
        assertEquals("整理需求清单", decision.instruction());
        assertEquals("我先让需求收集师和你对一遍", decision.speak());
        assertEquals("requirement", decision.stage());
    }

    /** 模型把 JSON 包在 ```json 代码块里是常见行为，必须能剥掉。 */
    @Test
    void 解析代码块包裹的决策() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("```json\n{\"action\":\"assign\",\"role\":\"coder\",\"instruction\":\"写接口\","
                        + "\"stage\":\"code\"}\n```");
        assertEquals("assign", decision.action());
        assertEquals("coder", decision.roleKey());
    }

    /** JSON 前后带解释文字时，截取第一个 { 到最后一个 } 仍能解析。 */
    @Test
    void 解析带前后解释的决策() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("我的判断如下：\n{\"action\":\"finish\",\"speak\":\"本轮到此为止\"}\n以上。");
        assertEquals("finish", decision.action());
        assertEquals("本轮到此为止", decision.speak());
    }

    /** 说要派活却没给角色：按「需要用户确认」处理，绝不盲派给某个默认角色。 */
    @Test
    void 派活缺角色时降级为问用户() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("{\"action\":\"assign\",\"speak\":\"我需要更多信息\"}");
        assertEquals("ask_user", decision.action());
        assertEquals("我需要更多信息", decision.speak());
    }

    /** 未知 action 按最保守的「问用户」处理（fail-safe，而不是猜一个动作）。 */
    @Test
    void 未知动作降级为问用户() {
        assertEquals(
                "ask_user",
                coordinator.parseDecision("{\"action\":\"deploy_now\"}").action());
    }

    /** 完全没有 JSON：把整段当作对用户说的话，并按「需要用户确认」处理。 */
    @Test
    void 非JSON输出当作对用户说的话() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("我不太确定你的意思，能再说清楚一点吗？");
        assertEquals("ask_user", decision.action());
        assertEquals("我不太确定你的意思，能再说清楚一点吗？", decision.speak());
    }

    /** 空输出：给出可读的追问，而不是抛异常让整轮调度崩掉。 */
    @Test
    void 空输出给出追问() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("   ");
        assertEquals("ask_user", decision.action());
        assertTrue(decision.speak() != null && !decision.speak().isBlank());
    }

    /** JSON 语法错误：同样降级为问用户，不抛异常。 */
    @Test
    void 非法JSON降级为问用户() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("{\"action\":\"assign\",\"role\":");
        assertEquals("ask_user", decision.action());
    }

    /** null 输入不炸。 */
    @Test
    void null输入不抛异常() {
        assertEquals("ask_user", coordinator.parseDecision(null).action());
    }
}
