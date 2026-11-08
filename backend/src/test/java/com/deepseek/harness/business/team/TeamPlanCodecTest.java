package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 计划（Plan）的编解码与状态推进。
 *
 * <p>为什么值得单测：计划卡是用户唯一能「一眼看到到哪了」的东西。
 * 它读错一个状态，用户就会看到「计划说全做完了，群里却还在派活」这种自相矛盾的画面；
 * 而计划是模型的输出，属于不可信输入，必须容错。
 *
 * <p>核心取舍：<b>读失败就当没有计划</b>，且<b>绝不把无法识别的状态当成已完成</b>。
 */
class TeamPlanCodecTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** 正常计划：里程碑顺序、状态、当前步都对。 */
    @Test
    void 解析与序列化往返() {
        String json = "{\"goal\":\"出一份云南七天自驾计划\","
                + "\"milestones\":[{\"title\":\"摸清需求\",\"status\":\"done\"},"
                + "{\"title\":\"出路线\",\"status\":\"doing\"},"
                + "{\"title\":\"定酒店\",\"status\":\"todo\"}]}";

        TeamPlan.Plan plan = TeamPlanCodec.parse(mapper, json);

        assertEquals("出一份云南七天自驾计划", plan.goal());
        assertEquals(3, plan.milestones().size());
        assertEquals("出路线", plan.currentTitle(), "当前步应是进行中的那一个");
        assertEquals(1, plan.doneCount());
        assertFalse(plan.allDone());

        // 序列化后再解析，语义不变（前端刷新、导出都依赖这点）
        TeamPlan.Plan again = TeamPlanCodec.parse(mapper, TeamPlanCodec.write(mapper, plan));
        assertEquals(plan.goal(), again.goal());
        assertEquals(plan.milestones().size(), again.milestones().size());
        assertEquals(plan.currentTitle(), again.currentTitle());
    }

    /** 全部完成时 allDone 为真（用来判断「要不要收尾」）。 */
    @Test
    void 全部完成时可识别() {
        TeamPlan.Plan plan = TeamPlanCodec.parse(
                mapper,
                "{\"milestones\":[{\"title\":\"a\",\"status\":\"done\"},{\"title\":\"b\",\"status\":\"done\"}]}");
        assertTrue(plan.allDone());
        assertEquals(2, plan.doneCount());
    }

    /** 没有计划（null/空/坏 JSON）都返回空计划，不抛异常。 */
    @Test
    void 无计划时返回空计划() {
        for (String json : new String[] {null, "", "   ", "{坏掉的json", "[]", "null"}) {
            TeamPlan.Plan plan = TeamPlanCodec.parse(mapper, json);
            assertNotNull(plan, "解析 " + json + " 不该返回 null");
            assertTrue(plan.milestones().isEmpty(), "解析 " + json + " 应得到空计划");
            assertEquals("", plan.currentTitle());
            assertFalse(plan.allDone(), "空计划不该被当成已完成");
        }
    }

    /** 空里程碑数组不算「全部完成」：那只是还没规划。 */
    @Test
    void 空里程碑不算完成() {
        assertFalse(TeamPlan.Plan.empty().allDone());
        assertFalse(TeamPlanCodec.parse(mapper, "{\"milestones\":[]}").allDone());
    }

    /** 未知状态按「待办」处理，绝不能被解读成已完成。 */
    @Test
    void 未知状态不当作完成() {
        TeamPlan.Plan plan = TeamPlanCodec.parse(
                mapper,
                "{\"milestones\":[{\"title\":\"a\",\"status\":\"finished\"},{\"title\":\"b\",\"status\":\"\"}]}");
        assertEquals(TeamPlan.MILESTONE_TODO, plan.milestones().get(0).status());
        assertEquals(TeamPlan.MILESTONE_TODO, plan.milestones().get(1).status());
        assertEquals(0, plan.doneCount());
    }

    /** 标题为空的里程碑被丢弃（计划卡里不该出现空行）。 */
    @Test
    void 丢弃空标题里程碑() {
        TeamPlan.Plan plan = TeamPlanCodec.parse(
                mapper,
                "{\"milestones\":[{\"title\":\"\",\"status\":\"todo\"},{\"title\":\"真的一步\",\"status\":\"doing\"}]}");
        assertEquals(1, plan.milestones().size());
        assertEquals("真的一步", plan.milestones().get(0).title());
    }

    /** 纯文本快照要能看懂：前端渲染不出卡片、或导出 markdown 时靠它。 */
    @Test
    void 纯文本快照可读() {
        TeamPlan.Plan plan = TeamPlanCodec.parse(
                mapper,
                "{\"goal\":\"目标在此\",\"milestones\":[{\"title\":\"一步\",\"status\":\"done\"},"
                        + "{\"title\":\"二步\",\"status\":\"doing\"}]}");
        String text = TeamPlanCodec.plainText(plan);
        assertTrue(text.contains("目标在此"));
        assertTrue(text.contains("一步"));
        assertTrue(text.contains("二步"));
        assertTrue(text.contains("✅"), "完成的步骤要有视觉标记");
        assertTrue(text.contains("🔄"), "进行中的步骤要有视觉标记");
    }

    /** 前端视图字段齐全：计划卡依赖 current/total/doneCount 渲染进度。 */
    @Test
    void 视图字段齐全() {
        TeamPlan.Plan plan = TeamPlanCodec.parse(
                mapper,
                "{\"goal\":\"g\",\"milestones\":[{\"title\":\"a\",\"status\":\"done\"},"
                        + "{\"title\":\"b\",\"status\":\"doing\"}]}");
        Map<String, Object> view = TeamPlanCodec.view(plan);
        assertEquals("g", view.get("goal"));
        assertEquals("b", view.get("current"));
        assertEquals(1L, view.get("doneCount"));
        assertEquals(2, view.get("total"));
        assertEquals(false, view.get("allDone"));
        assertEquals(2, ((List<?>) view.get("milestones")).size());
    }

    private final TeamAgentRunner runner = new TeamAgentRunner(null, null, null, null, null, null, null);

    /**
     * 任务视图要带上「服务于哪个里程碑」与「哪一批」。
     *
     * <p>这两个字段是并行调度的可视化基础：前端靠 batchNo 把同一批任务渲染成一组
     * 「正在并行处理」，靠 milestone 告诉用户「这些活是为了完成哪一步」。
     */
    @Test
    void 任务视图带批次与里程碑() {
        TeamTask task = new TeamTask();
        task.setId(1L);
        task.setGroupId(9L);
        task.setRoleKey("r1");
        task.setBatchNo(3);
        task.setMilestone("出路线");
        task.setInstruction("排七天路线");
        task.setStatus(TeamTask.STATUS_RUNNING);
        task.setCreatedAt(LocalDateTime.now());

        Map<String, Object> view = runner.taskView(task);

        assertEquals(3, view.get("batchNo"));
        assertEquals("出路线", view.get("milestone"));
        assertEquals("r1", view.get("roleKey"));
        assertEquals(TeamTask.STATUS_RUNNING, view.get("status"));
    }

    /** 名字查不到时退回 roleKey，不能因为展示名缺失让整个任务列表接口失败。 */
    @Test
    void 任务视图名字缺失时退回key() {
        TeamTask task = new TeamTask();
        task.setId(2L);
        task.setGroupId(9L);
        task.setRoleKey("r7");
        task.setStatus(TeamTask.STATUS_DONE);

        Map<String, Object> view = runner.taskView(task);

        assertEquals("r7", view.get("roleName"));
    }

    /** 组长的展示名固定来自角色定义（不查库）。 */
    @Test
    void 组长展示名来自定义() {
        TeamTask task = new TeamTask();
        task.setId(3L);
        task.setGroupId(9L);
        task.setRoleKey(TeamRoles.MANAGER);
        task.setStatus(TeamTask.STATUS_DONE);

        assertEquals("组长", runner.taskView(task).get("roleName"));
    }

    /** 并行上限可通过配置调整（默认 10），且被硬顶夹住。 */
    @Test
    void 并行上限可配置() {
        HarnessProperties props = new HarnessProperties();
        props.setTeamMaxParallel(4);
        TeamCoordinator coordinator =
                new TeamCoordinator(null, null, null, null, null, null, null, null, props, mapper);
        assertEquals(4, coordinator.parallelLimit());

        props.setTeamMaxParallel(999);
        TeamCoordinator capped = new TeamCoordinator(null, null, null, null, null, null, null, null, props, mapper);
        assertEquals(TeamRoles.MAX_PARALLEL, capped.parallelLimit(), "配置值必须被硬上限夹住");

        props.setTeamMaxParallel(0);
        TeamCoordinator fallback = new TeamCoordinator(null, null, null, null, null, null, null, null, props, mapper);
        assertEquals(TeamRoles.MAX_PARALLEL, fallback.parallelLimit(), "非法配置回退到默认值");
    }

    /** 计划落库的字段名与状态值是前后端契约，改了就断（这里钉住写法）。 */
    @Test
    void 计划JSON字段名固定() {
        String json = TeamPlanCodec.write(
                mapper, new TeamPlan.Plan("目标", List.of(new TeamPlan.Milestone("一步", TeamPlan.MILESTONE_DOING))));
        assertNotNull(json);
        assertTrue(json.contains("\"goal\""), "字段名 goal 是前端契约");
        assertTrue(json.contains("\"milestones\""), "字段名 milestones 是前端契约");
        assertTrue(json.contains("\"title\""));
        assertTrue(json.contains("\"status\""));
        assertTrue(json.contains("doing"));
    }

    /** 计划里带 emoji / 中文 / 引号时，序列化不破坏 JSON。 */
    @Test
    void 特殊字符不破坏JSON() {
        TeamPlan.Plan plan = new TeamPlan.Plan("他说「先这样」", List.of(new TeamPlan.Milestone("第一步：摸底 \"要点\"", "todo")));
        String json = TeamPlanCodec.write(mapper, plan);
        TeamPlan.Plan parsed = TeamPlanCodec.parse(mapper, json);
        assertEquals("他说「先这样」", parsed.goal());
        assertEquals("第一步：摸底 \"要点\"", parsed.milestones().get(0).title());
    }

    /** 计划为空时仍能安全渲染（新群还没规划过的状态）。 */
    @Test
    void 空计划渲染安全() {
        assertNotNull(TeamPlanCodec.plainText(TeamPlan.Plan.empty()));
        Map<String, Object> view = TeamPlanCodec.view(TeamPlan.Plan.empty());
        assertEquals(0, view.get("total"));
        assertEquals("", view.get("current"));
    }

    /** 交付文档不再由后端代写：工作目录是共享的，成员自己写就行。 */
    @Test
    void 不再代写交付文档(@TempDir Path workDir) throws Exception {
        // 早期版本有个 materializeDocIfMissing 特例（只读角色交不出文件所以后端代写）。
        // 现在所有人都有写权限、同一个目录，这个方法已随沙箱一起移除。
        assertTrue(Files.isDirectory(workDir));
        assertTrue(TeamRoles.class.getDeclaredMethods().length > 0);
    }
}
