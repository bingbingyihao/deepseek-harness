package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * 调度进行中「插话」的行为约束。
 *
 * <p>为什么值得单测：这段逻辑决定「用户在一轮调度跑着的时候说的那句话会不会真的生效」。
 * 早期的实现直接 409 拒绝，用户被锁在门外；改成插话后，真正的风险变成
 * <b>插话被静默丢掉</b>或<b>串到下一轮</b>——两者都表现为「我说了但它没照做」，
 * 是最难让用户理解、也最难定位的失败形态。因此这里逐条钉住语义。
 *
 * <p>并行改造后多了一个新风险：一批可能有多个成员同时在跑，
 * 插话要送到<b>所有</b>正在干活的会话，而不是只发给其中一个。
 */
class TeamCoordinatorSupplementTest {

    private final TeamCoordinator coordinator =
            new TeamCoordinator(null, null, null, null, null, null, null, null, null, new ObjectMapper());

    private static final Long GROUP = 42L;

    /** 空闲时队列应为空：不能让上一轮的残留插话串到这一轮。 */
    @Test
    void 新群没有待消费插话() {
        assertFalse(coordinator.hasPendingInputs(GROUP));
        assertNull(coordinator.drainPendingInputs(GROUP));
    }

    /** 入队后能取出，且取出即清空（只消费一次，不重复生效）。 */
    @Test
    void 插话入队后可取走且只生效一次() {
        coordinator.enqueueInput(GROUP, "先别急着出终稿，把数据核对一下");
        assertTrue(coordinator.hasPendingInputs(GROUP));

        assertEquals("先别急着出终稿，把数据核对一下", coordinator.drainPendingInputs(GROUP));
        assertFalse(coordinator.hasPendingInputs(GROUP), "取走后队列必须为空");
        assertNull(coordinator.drainPendingInputs(GROUP), "同一条插话不该被消费第二次");
    }

    /** 多条插话按用户发言顺序合并，不能乱序。 */
    @Test
    void 多条插话按发言顺序合并() {
        coordinator.enqueueInput(GROUP, "第一句");
        coordinator.enqueueInput(GROUP, "第二句");
        assertEquals("第一句\n第二句", coordinator.drainPendingInputs(GROUP));
    }

    /** 空白插话不占队列位（用户误按回车不该产生一条空要求）。 */
    @Test
    void 空白插话不入队() {
        coordinator.enqueueInput(GROUP, "   ");
        coordinator.enqueueInput(GROUP, "");
        coordinator.enqueueInput(GROUP, null);
        assertFalse(coordinator.hasPendingInputs(GROUP));
    }

    /** 插话前后空白被裁掉，避免喂给模型时出现无意义的空行。 */
    @Test
    void 插话两端空白被裁剪() {
        coordinator.enqueueInput(GROUP, "  改成只写结论    ");
        assertEquals("改成只写结论", coordinator.drainPendingInputs(GROUP));
    }

    /** 清空后不再有残留（停止调度时调用）。 */
    @Test
    void 清空后不再有插话() {
        coordinator.enqueueInput(GROUP, "随便说点");
        coordinator.clearPendingInputs(GROUP);
        assertFalse(coordinator.hasPendingInputs(GROUP));
    }

    /** 群与群之间互不干扰：A 群的插话不该被 B 群消费。 */
    @Test
    void 不同群的插话互相隔离() {
        Long other = 43L;
        coordinator.enqueueInput(GROUP, "A 群的要求");
        coordinator.enqueueInput(other, "B 群的要求");

        assertEquals("A 群的要求", coordinator.drainPendingInputs(GROUP));
        assertEquals("B 群的要求", coordinator.drainPendingInputs(other));
    }

    /**
     * 超出上限时丢弃最早的：用户狂发十几条时不能把模型上下文撑爆。
     *
     * <p>这里断言的是「保留最近的、丢最早的」这一方向——反过来会让最新意图被丢掉，
     * 而用户最后说的那句往往才是真正的纠偏。
     */
    @Test
    void 超出上限时丢弃最早的插话() {
        for (int i = 1; i <= 25; i++) {
            coordinator.enqueueInput(GROUP, "第" + i + "句");
        }
        String drained = coordinator.drainPendingInputs(GROUP);
        assertTrue(drained.startsWith("第6句"), "最早的几条应被丢弃，实际开头：" + drained);
        assertTrue(drained.endsWith("第25句"), "最新一条必须保留，实际结尾：" + drained);
    }

    /** 合并时保留原文并把插话标成「补充说明」，让模型知道它不是新任务。 */
    @Test
    void 合并插话保留原话并标注为补充() {
        String merged = coordinator.mergeInputs("做一份云南旅行计划", "先只做七天");
        assertTrue(merged.contains("做一份云南旅行计划"), "原本那句不能丢");
        assertTrue(merged.contains("先只做七天"), "插话不能丢");
        assertTrue(merged.indexOf("做一份云南旅行计划") < merged.indexOf("先只做七天"), "顺序应与用户发言一致");
        assertTrue(merged.contains("补充"), "应标明这是中途补充，避免模型当成新任务");
    }

    /** 只有插话没有原话时，直接返回插话（不产生多余的前缀）。 */
    @Test
    void 只有插话时直接返回插话() {
        assertEquals("就这一句", coordinator.mergeInputs(null, "就这一句"));
        assertEquals("就这一句", coordinator.mergeInputs("  ", "就这一句"));
    }

    /** 没有插话时原话保持不变（插话缺失不该污染原指令）。 */
    @Test
    void 没有插话时原话不变() {
        assertEquals("做一份云南旅行计划", coordinator.mergeInputs("做一份云南旅行计划", null));
        assertEquals("做一份云南旅行计划", coordinator.mergeInputs("做一份云南旅行计划", "   "));
    }

    /** 两种受理模式必须是不同取值：前端据此区分「开新一轮」与「插进当前轮」。 */
    @Test
    void 受理模式取值可区分() {
        assertEquals("started", TeamCoordinator.MODE_STARTED);
        assertEquals("supplement", TeamCoordinator.MODE_SUPPLEMENT);
        assertFalse(TeamCoordinator.MODE_STARTED.equals(TeamCoordinator.MODE_SUPPLEMENT));
    }

    /** 未注入配置时并行上限取默认值（10），不会变成 0 导致「一批永远派不出去」。 */
    @Test
    void 未配置时并行上限取默认值() {
        assertEquals(TeamRoles.MAX_PARALLEL, coordinator.parallelLimit());
        assertTrue(coordinator.parallelLimit() > 0, "并行上限为 0 会让任何一批都派不出去");
    }
}
