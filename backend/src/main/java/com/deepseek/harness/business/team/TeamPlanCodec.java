package com.deepseek.harness.business.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

/**
 * 计划 JSON 的读写。
 *
 * <p>为什么单独抽一个编解码器：计划的「读」与「写」出现在四个地方
 * （组长决策解析、落库、拼上下文、前端视图），任何一处理解不一致都会让用户看到
 * 「计划卡说完成了、群里却还在派活」这种自相矛盾的状态。集中一处，只有一种解读。
 *
 * <p>容错原则：<b>读不出来就当没有计划</b>（而不是抛异常）。计划只是展示与决策辅助，
 * 坏一个 JSON 字段不该让整轮协作崩掉；但反过来，绝不能在读失败时凭空造一个"已完成"的计划。
 */
@Slf4j
public final class TeamPlanCodec {

    private TeamPlanCodec() {}

    /** 解析计划 JSON；为空/损坏时返回空计划（不抛异常）。 */
    public static TeamPlan.Plan parse(ObjectMapper mapper, String json) {
        if (!StringUtils.hasText(json) || mapper == null) {
            return TeamPlan.Plan.empty();
        }
        try {
            JsonNode root = mapper.readTree(json);
            String goal = root.path("goal").asText("");
            List<TeamPlan.Milestone> milestones = TeamPlan.parseMilestones(root.get("milestones"));
            return new TeamPlan.Plan(goal, milestones);
        } catch (Exception e) {
            log.warn("解析群计划失败，按无计划处理: {}", e.getMessage());
            return TeamPlan.Plan.empty();
        }
    }

    /** 序列化计划；失败时返回 null（调用方把 null 当"没计划"处理）。 */
    public static String write(ObjectMapper mapper, TeamPlan.Plan plan) {
        if (mapper == null || plan == null) {
            return null;
        }
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("goal", plan.goal() == null ? "" : plan.goal());
            List<Map<String, Object>> items = new ArrayList<>();
            if (plan.milestones() != null) {
                for (TeamPlan.Milestone m : plan.milestones()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("title", m.title());
                    item.put("status", m.status());
                    items.add(item);
                }
            }
            root.put("milestones", items);
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("序列化群计划失败: {}", e.getMessage());
            return null;
        }
    }

    /** 计划卡正文（人可读）：前端渲染不出卡片、或导出成 markdown 时仍能看懂。 */
    public static String plainText(TeamPlan.Plan plan) {
        StringBuilder sb = new StringBuilder();
        if (plan.goal() != null && !plan.goal().isBlank()) {
            sb.append("目标：").append(plan.goal().trim()).append('\n');
        }
        if (plan.milestones() == null || plan.milestones().isEmpty()) {
            sb.append("（暂无里程碑）");
            return sb.toString();
        }
        for (TeamPlan.Milestone m : plan.milestones()) {
            sb.append(
                    switch (m.status()) {
                        case TeamPlan.MILESTONE_DONE -> "✅ ";
                        case TeamPlan.MILESTONE_DOING -> "🔄 ";
                        default -> "⬜ ";
                    });
            sb.append(m.title()).append('\n');
        }
        return sb.toString().trim();
    }

    /** 计划视图（前端计划卡消费）。 */
    public static Map<String, Object> view(TeamPlan.Plan plan) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("goal", plan.goal());
        List<Map<String, Object>> items = new ArrayList<>();
        if (plan.milestones() != null) {
            for (TeamPlan.Milestone m : plan.milestones()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("title", m.title());
                item.put("status", m.status());
                items.add(item);
            }
        }
        view.put("milestones", items);
        view.put("current", plan.currentTitle());
        view.put("doneCount", plan.doneCount());
        view.put("total", items.size());
        view.put("allDone", plan.allDone());
        return view;
    }
}
