package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * 组长决策的解析容错。
 *
 * <p>为什么值得单测：这段逻辑消费的是<b>模型的自由输出</b>，而它决定「派给谁、派几件、能不能并行」。
 * 真实模型经常把 JSON 包在代码块里、前后加解释、或者干脆漏字段。
 * 每一种情况的处理方式都必须是确定的，否则线上会表现成「群卡住不动、还看不到原因」。
 *
 * <p>并行的引入让解析多了一层语义：{@code tasks} 是一个数组，
 * 解析错了会让本该同时干的活变成串行、或把有依赖的活错误地并行。
 */
class TeamCoordinatorDecisionTest {

    private final TeamCoordinator coordinator =
            new TeamCoordinator(null, null, null, null, null, null, null, null, null, new ObjectMapper());

    /** 标准 JSON：字段全部正确解析，包括一批多个任务。 */
    @Test
    void 解析标准决策() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("{\"thought\":\"两件事互不依赖\",\"speak\":\"我让两个人同时弄\","
                + "\"action\":\"assign\",\"tasks\":["
                + "{\"role\":\"r1\",\"instruction\":\"排路线\"},"
                + "{\"role\":\"r2\",\"instruction\":\"算预算\"}],"
                + "\"milestones\":[{\"title\":\"摸清需求\",\"status\":\"done\"},"
                + "{\"title\":\"出方案\",\"status\":\"doing\"}],\"goal\":\"云南七日自驾\"}");
        assertEquals("assign", decision.action());
        assertEquals(2, decision.assignments().size(), "同一批两个任务必须都解析出来");
        assertEquals("r1", decision.assignments().get(0).roleKey());
        assertEquals("排路线", decision.assignments().get(0).instruction());
        assertEquals("r2", decision.assignments().get(1).roleKey());
        assertEquals("我让两个人同时弄", decision.speak());
        assertEquals(2, decision.milestones().size());
        assertEquals("云南七日自驾", decision.planGoal());
    }

    /** 模型把 JSON 包在 ```json 代码块里是常见行为，必须能剥掉。 */
    @Test
    void 解析代码块包裹的决策() {
        TeamCoordinator.Decision decision = coordinator.parseDecision(
                "```json\n{\"action\":\"assign\",\"tasks\":[{\"role\":\"r1\",\"instruction\":\"写初稿\"}]}\n```");
        assertEquals("assign", decision.action());
        assertEquals("r1", decision.assignments().get(0).roleKey());
    }

    /** JSON 前后带解释文字时，截取第一个 { 到最后一个 } 仍能解析。 */
    @Test
    void 解析带前后解释的决策() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("我的判断如下：\n{\"action\":\"finish\",\"speak\":\"这轮就这样\"}\n以上。");
        assertEquals("finish", decision.action());
        assertEquals("这轮就这样", decision.speak());
    }

    /** 最早期的单任务写法（role + instruction）仍要能解析：模型偶尔会走回旧格式。 */
    @Test
    void 兼容单任务写法() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"action\":\"assign\",\"role\":\"r1\",\"instruction\":\"整理素材\"}");
        assertEquals("assign", decision.action());
        assertEquals(1, decision.assignments().size());
        assertEquals("r1", decision.assignments().get(0).roleKey());
        assertEquals("整理素材", decision.assignments().get(0).instruction());
    }

    /** 用名字而不是 key 派活也要能解析（组长偶尔会写「让撰稿人写」）。 */
    @Test
    void 支持按名字派活() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"action\":\"assign\",\"tasks\":[{\"name\":\"撰稿人\",\"task\":\"写引言\"}]}");
        assertEquals("assign", decision.action());
        assertEquals("撰稿人", decision.assignments().get(0).roleName());
        assertEquals("写引言", decision.assignments().get(0).instruction());
    }

    /** 点名新帮手（roles）要能解析出名字/头像/职责/提示词。 */
    @Test
    void 解析新增角色() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"action\":\"assign\",\"roles\":[{\"name\":\"路线规划师\",\"emoji\":\"🗺️\","
                        + "\"duty\":\"排路线\",\"prompt\":\"你是路线规划师\"}],"
                        + "\"tasks\":[{\"role\":\"r1\",\"instruction\":\"先看地图\"}]}");
        assertEquals(1, decision.roles().size());
        TeamPlan.RoleSpec spec = decision.roles().get(0);
        assertEquals("路线规划师", spec.name());
        assertEquals("🗺️", spec.emoji());
        assertEquals("排路线", spec.duty());
        assertEquals("你是路线规划师", spec.prompt());
    }

    /** 说要派活却没给具体任务：按「需要用户确认」处理，绝不盲派给某个默认角色。 */
    @Test
    void 派活缺任务时降级为问用户() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("{\"action\":\"assign\",\"speak\":\"我需要更多信息\"}");
        assertEquals("ask_user", decision.action());
        assertEquals("我需要更多信息", decision.speak());
        assertTrue(decision.assignments().isEmpty());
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
        assertEquals(
                "ask_user",
                coordinator.parseDecision("{\"action\":\"assign\",\"tasks\":[").action());
    }

    /** null 输入不炸。 */
    @Test
    void null输入不抛异常() {
        assertEquals("ask_user", coordinator.parseDecision(null).action());
    }

    /** 里程碑状态归一化：未知状态按「待办」，绝不能被解读成「已完成」。 */
    @Test
    void 里程碑状态归一化() {
        TeamCoordinator.Decision decision = coordinator.parseDecision("{\"action\":\"finish\",\"milestones\":["
                + "{\"title\":\"一步\",\"status\":\"done\"},"
                + "{\"title\":\"二步\",\"status\":\"瞎写的\"},"
                + "{\"title\":\"三步\"}]}");
        assertEquals(TeamPlan.MILESTONE_DONE, decision.milestones().get(0).status());
        assertEquals(TeamPlan.MILESTONE_TODO, decision.milestones().get(1).status(), "未知状态不该被当成完成");
        assertEquals(TeamPlan.MILESTONE_TODO, decision.milestones().get(2).status());
    }

    /** 纯字符串数组形式的里程碑也要支持（模型常这么简写）。 */
    @Test
    void 支持简化里程碑写法() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"action\":\"finish\",\"milestones\":[\"理清需求\",\"出初稿\"]}");
        assertEquals(2, decision.milestones().size());
        assertEquals("理清需求", decision.milestones().get(0).title());
        assertEquals(TeamPlan.MILESTONE_TODO, decision.milestones().get(0).status());
    }

    /** 决策里的 thought 不落库、不展示给用户：它只是模型的自我说明。 */
    @Test
    void 决策不暴露内部思考() {
        TeamCoordinator.Decision decision =
                coordinator.parseDecision("{\"action\":\"finish\",\"thought\":\"内部推理\",\"speak\":\"给用户的话\"}");
        assertFalse(decision.speak().contains("内部推理"));
        assertEquals("给用户的话", decision.speak());
    }
}
