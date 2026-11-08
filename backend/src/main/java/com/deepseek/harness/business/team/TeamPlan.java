package com.deepseek.harness.business.team;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * 组长（核心 agent）为整个群拟定的「计划」与「一次派活的批次」。
 *
 * <p>这套结构取代了早期的「固定阶段流水线」。差别不在于字段多少，而在于<b>谁说了算</b>：
 * 早期是代码里写死 requirement→design→code→…，组长只能在既定轨道上选下一个角色；
 * 现在是组长自己决定要做哪几件事、几件能同时干、什么时候算做完。
 * 写论文、做旅游计划、写文档、聊天都不需要改代码就能跑。
 *
 * <p>计划以 JSON 落库（{@code team_group.plan_json}），因此这里同时提供解析与序列化，
 * 让「模型输出 → 结构化计划 → 前端计划卡」这条链路只有一个真相来源。
 */
public final class TeamPlan {

    /** 里程碑状态：待办 / 进行中 / 已完成。 */
    public static final String MILESTONE_TODO = "todo";

    public static final String MILESTONE_DOING = "doing";

    public static final String MILESTONE_DONE = "done";

    /**
     * 一个里程碑（＝用户视角的一步）。
     *
     * <p>刻意只用「标题 + 状态」两个字段：里程碑是给用户看进度的，不是给机器做状态机的。
     * 字段一多，模型就会开始维护一份自己都不遵守的表格，反而看不懂。
     */
    public record Milestone(String title, String status) {

        /** 状态归一化：未知值按「待办」处理（fail-safe，不猜"已完成"）。 */
        public Milestone normalized() {
            String value = status == null ? "" : status.trim().toLowerCase(java.util.Locale.ROOT);
            if (!MILESTONE_DOING.equals(value) && !MILESTONE_DONE.equals(value)) {
                value = MILESTONE_TODO;
            }
            return new Milestone(title == null ? "" : title.trim(), value);
        }
    }

    /** 组长点名的一个角色（首次规划时创建，之后按 key 派活）。 */
    public record RoleSpec(String key, String name, String emoji, String duty, String prompt) {}

    /** 一次派活：派给谁、让他做什么。 */
    public record Assignment(String roleKey, String roleName, String instruction) {}

    /** 群的完整计划：目标 + 里程碑。 */
    public record Plan(String goal, List<Milestone> milestones) {

        public static Plan empty() {
            return new Plan("", List.of());
        }

        /** 当前进行中的里程碑标题（没有则取第一个未完成的）。 */
        public String currentTitle() {
            if (milestones == null || milestones.isEmpty()) {
                return "";
            }
            for (Milestone m : milestones) {
                if (MILESTONE_DOING.equals(m.status())) {
                    return m.title();
                }
            }
            for (Milestone m : milestones) {
                if (!MILESTONE_DONE.equals(m.status())) {
                    return m.title();
                }
            }
            return milestones.get(milestones.size() - 1).title();
        }

        /** 已完成里程碑数（前端进度条用）。 */
        public long doneCount() {
            return milestones == null
                    ? 0
                    : milestones.stream()
                            .filter(m -> MILESTONE_DONE.equals(m.status()))
                            .count();
        }

        /** 是否全部完成。 */
        public boolean allDone() {
            return milestones != null && !milestones.isEmpty() && doneCount() == milestones.size();
        }
    }

    private TeamPlan() {}

    /**
     * 解析计划 JSON 里的 {@code plan} 字段。
     *
     * <p>容错方向刻意定成「宁可少显示一步，也不要把计划显示成已完成」：
     * 状态无法识别时按「待办」处理，标题为空的条目直接丢弃。
     */
    public static List<Milestone> parseMilestones(JsonNode node) {
        List<Milestone> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode item : node) {
            String title;
            String status;
            if (item.isTextual()) {
                // 允许模型简化成 ["理清需求", "出初稿"] 这种纯字符串数组
                title = item.asText();
                status = MILESTONE_TODO;
            } else {
                title = text(item, "title");
                if (title.isEmpty()) {
                    title = text(item, "name");
                }
                status = text(item, "status");
            }
            if (title.isBlank()) {
                continue;
            }
            out.add(new Milestone(title, status).normalized());
        }
        return out;
    }

    /** 解析角色清单（首次规划时用）。 */
    public static List<RoleSpec> parseRoles(JsonNode node) {
        List<RoleSpec> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode item : node) {
            if (!item.isObject()) {
                continue;
            }
            String name = text(item, "name");
            if (name.isBlank()) {
                name = text(item, "displayName");
            }
            if (name.isBlank()) {
                continue;
            }
            out.add(new RoleSpec(
                    text(item, "key"), name, text(item, "emoji"), text(item, "duty"), text(item, "prompt")));
        }
        return out;
    }

    /** 解析一批派活。 */
    public static List<Assignment> parseAssignments(JsonNode node) {
        List<Assignment> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode item : node) {
            if (!item.isObject()) {
                continue;
            }
            String key = text(item, "role");
            if (key.isBlank()) {
                key = text(item, "roleKey");
            }
            String name = text(item, "name");
            if (name.isBlank()) {
                name = text(item, "roleName");
            }
            String instruction = text(item, "instruction");
            if (instruction.isBlank()) {
                instruction = text(item, "task");
            }
            if (key.isBlank() && name.isBlank()) {
                continue;
            }
            out.add(new Assignment(key, name, instruction));
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return "";
        }
        return value.asText("").trim();
    }
}
