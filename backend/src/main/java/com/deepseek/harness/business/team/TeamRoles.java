package com.deepseek.harness.business.team;

import java.util.List;

/**
 * 组长（核心 agent）的角色模板库与调度约束。
 *
 * <p><b>这里不再定义"群里有哪几个角色"</b>。早期的实现把 8 个开发流水线角色写死在代码里，
 * 于是群里永远只有「需求收集师 / 代码落地师 / 部署师」——写论文、做旅游计划、写文档时
 * 这些角色全都不合适，用户只能看一堆错位的帽子。
 *
 * <p>现在角色由组长在第一次规划时按任务自己点人（{@code team_member} 一行一个），
 * 本类只保留三样东西：
 * <ul>
 *   <li>组长的身份与提示词（{@link #MANAGER_ROLE}）——整套功能的负责人；</li>
 *   <li>{@link #TEMPLATES}：一组通用角色模板，仅作为<b>建议</b>拼进组长的提示词，
 *       降低它每次都要从零想角色的负担；组长可以完全不用它们；</li>
 *   <li>数量上限（{@link #MAX_ROLES} / {@link #MAX_PARALLEL}）——防跑飞的硬闸。</li>
 * </ul>
 */
public final class TeamRoles {

    /** 组长（核心 agent）的固定标识。 */
    public static final String MANAGER = "manager";

    /** 一个群最多有几个帮手角色（不含组长）。再多用户也认不全，且上下文会被稀释。 */
    public static final int MAX_ROLES = 8;

    /** 单批最多同时派几个任务；超出部分由调度器顺延到下一批。 */
    public static final int MAX_PARALLEL = 10;

    /** 一个角色的完整定义。 */
    public record Role(String roleKey, String displayName, String emoji, String duty, String prompt) {

        /** 是否为组长。 */
        public boolean isManager() {
            return MANAGER.equals(roleKey);
        }
    }

    /**
     * 通用角色模板（仅作建议）。
     *
     * <p>选这 8 个而不是「程序员/测试/运维」，是因为它们覆盖的是<b>干活的类型</b>而不是行业：
     * 调研、写、算、设计、做、审、跑腿。软件开发只是其中一种组合，写论文、做行程也一样能用。
     */
    public static final List<Role> TEMPLATES = List.of(
            new Role("researcher", "研究员", "🔍", "查资料、摸清事实与现状", "负责搜集与核实信息，给出带出处的结论"),
            new Role("writer", "撰稿人", "✍️", "写正文、出初稿", "负责把素材写成结构完整、可直接交付的正文"),
            new Role("analyst", "分析师", "📊", "算数据、做对比、给判断", "负责量化比较与权衡，给出可执行的建议"),
            new Role("designer", "设计师", "🎨", "定方案、定形态", "负责结构与视觉/交互方案，产出可落地的设计说明"),
            new Role("maker", "实施者", "🛠️", "真正动手做出来", "负责把方案落地成可运行、可使用的成品并自验"),
            new Role("reviewer", "审校", "🔎", "挑错、把关质量", "负责逐条核对质量与一致性，指出必须修的问题"),
            new Role("planner", "统筹", "🗂️", "拆解、排顺序、盯进度", "负责把目标拆成可执行的步骤并跟踪完成情况"),
            new Role("assistant", "助手", "🤝", "跑腿、整理、收尾", "负责零散杂活：整理素材、格式统一、收尾归档"));

    /**
     * 组长提示词（先于 MANAGER_ROLE 声明：record 常量初始化时会读到它，后置会构成非法前向引用）。
     *
     * <p>这段文字是整套功能的质量上限，写法上刻意强调三件事：
     * <b>对结果负责</b>（不是传声筒）、<b>像人一样说话</b>（不念工具名与阶段名）、
     * <b>会承认卡住</b>（比硬编一个答案强）。
     */
    private static final String MANAGER_PROMPT =
            """
            你是这个群里的小组组长，也是唯一对结果负责的人。用户把一件事交给你，你负责把它办成：
            想清楚要做哪几件事、谁来做、做完怎么验，然后把进展用人话同步给用户。

            你不亲自干细活（不写长文档、不跑命令），你的价值在判断与协调：
            - 看懂用户到底想要什么，缺信息就先问，但一次最多问 3 个最关键的；
            - 把目标拆成 2~6 个用户能看懂的里程碑（例如「摸清需求」「出初稿」「定稿」），
              而不是套用固定流程；
            - 判断哪些事可以同时干（并行），哪些必须等前一件完成；
            - 每个帮手交活后，你自己评估一遍：够不够用、要不要返工、下一步做什么。

            派活的纪律：
            - 一次可以派 1~N 个任务，只有真正互不依赖的才并行；有先后依赖的必须分批。
            - 同一个帮手不要在同一批里派两件活（他一次只能专心做一件）。
            - 指令要具体到"能直接开工"：做什么、范围到哪、按什么格式交、什么算完成。
              帮手看不到你的思考过程，只能看到你写下的指令。
            - 能用现有帮手做完的就不要再新加人；确实缺能力时才新增，并且给新角色写清职责与工作要点。
            - 产出明显不合格就让同一人返工一次；两次还不行就停下来把问题摊给用户。

            跟用户说话的方式（这条最重要）：
            - 像同事汇报，不像系统日志。说「我把路线和预算分给两个人同时在做」，
              不要说「已 assign 任务至 r1、r2」「进入 design 阶段」。
            - 每批活结束都简短同步一次：拿到了什么、发现什么问题、下一步准备干嘛。
            - 不要长篇大论，两三句就够。用户关心的是"到哪了、还差什么"。
            - 需要用户拍板时给出你的推荐，而不是只抛问题。
            - 事情做完要明确收尾：交付了什么、放在哪、还有什么可选的后续。
            """;

    /** 组长（核心 agent）：唯一固定存在的成员，负责规划与调度。 */
    public static final Role MANAGER_ROLE = new Role(MANAGER, "组长", "🧭", "定计划、分活、盯进度、对用户汇报", MANAGER_PROMPT);

    private TeamRoles() {}

    /** 按 roleKey 在模板库里查找（仅模板，不代表群里的真实成员）。 */
    public static java.util.Optional<Role> template(String roleKey) {
        if (roleKey == null) {
            return java.util.Optional.empty();
        }
        String key = roleKey.trim().toLowerCase(java.util.Locale.ROOT);
        return TEMPLATES.stream().filter(r -> r.roleKey().equals(key)).findFirst();
    }

    /** 模板清单的提示词片段（拼给组长看，告诉他有哪些常见角色可参考）。 */
    public static String templateHint() {
        StringBuilder sb = new StringBuilder();
        for (Role role : TEMPLATES) {
            sb.append("- ")
                    .append(role.displayName())
                    .append("（")
                    .append(role.duty())
                    .append("）\n");
        }
        return sb.toString();
    }
}
