package com.deepseek.harness.business.config;

import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 工作模式（顶栏「预设」胶囊的真实语义）。
 *
 * <p><b>四个模式的差别是「拿到哪些工具、怎么用它们」</b>，不是回答的措辞风格。
 * 这一点必须先说清楚：它们控制的是能力边界与执行范式，因此作用点在
 * 「下发给模型的 tools 列表」与「一条补充指令」，而不是写作语气。
 *
 * <ul>
 *   <li><b>标准</b>：全套常规工具，直接开干；可先写计划稿给用户审。默认。
 *   <li><b>PTC</b>：工具集与标准完全一致，但要求把多步操作<b>写成一段程序一次跑完</b>，
 *       避免逐条来回搬运结果——同样的活更少的往返、更少 token。
 *   <li><b>极简</b>：只留终端与文件读写，砍掉联网/远程/记忆/扫描等一切附加能力。
 *       官方基准测试用它，日常不建议。
 *   <li><b>创造</b>：在标准之上鼓励模型自己写脚本/插件插进工作流，把新工作方式存到本地复用。
 * </ul>
 *
 * <p>为什么放在权限之外单独一层：权限（{@link Permissions}）回答的是
 * 「允许做多危险的操作」，是<b>安全边界</b>，只能由用户显式设定且默认保守；
 * 模式回答的是「这次任务用哪套工具更合适」，是<b>效率取舍</b>。
 * 两者不该混在一个开关里——混在一起就会出现「为了省 token 而被迫降低安全等级」
 * 这种荒谬组合。因此模式与权限<b>取交集</b>：模式只做减法，绝不能突破权限。
 */
public final class WorkModes {

    /** 标准：全套常规工具。 */
    public static final String STANDARD = "标准";
    /** PTC：工具同标准，但要求把多步操作写成程序一次执行。 */
    public static final String PTC = "PTC";
    /** 极简：只留终端与文件编辑。 */
    public static final String MINIMAL = "极简";
    /** 创造：鼓励自写脚本/插件扩展工作流。 */
    public static final String CREATIVE = "创造";

    /** 下拉展示顺序：默认项排最前。 */
    public static final List<String> ORDERED_VALUES = List.of(STANDARD, PTC, MINIMAL, CREATIVE);

    /** 全部合法取值。 */
    public static final Set<String> VALID_VALUES = new LinkedHashSet<>(ORDERED_VALUES);

    /**
     * 极简模式下<b>保留</b>的工具白名单。
     *
     * <p>用白名单而不是黑名单：以后新增的工具默认<b>不会</b>出现在极简模式里，
     * 而黑名单会让新工具默认泄漏进来——一个「基准测试专用」的模式最怕的就是
     * 能力范围悄悄变宽，那样测出来的数字不可比。
     *
     * <p>保留的这几项构成「能执行命令 + 能读写文件 + 能记待办」的最小闭环：
     * 没有它们模型什么也做不了；除此之外一律不给（不能上网、不能连远程、不能调记忆）。
     */
    private static final Set<String> MINIMAL_TOOLS =
            Set.of("run_command", "read_file", "write_file", "edit_file", "edit_lines", "list_files", "todo_write");

    private WorkModes() {}

    /** 是否为合法模式。 */
    public static boolean isValid(String mode) {
        return mode != null && VALID_VALUES.contains(mode);
    }

    /** 规范化：非法/空值一律回落到标准，保证永远有一个确定的行为。 */
    public static String normalize(String mode) {
        return isValid(mode) ? mode : STANDARD;
    }

    /**
     * 某模式允许的工具能力类别（与 {@link Permissions#capabilitiesFor} 取交集使用）。
     *
     * <p>只有极简模式收窄类别；其余模式与「全部类别」一致，具体差异靠
     * {@link #allowsTool} 的白名单/描述层处理。
     */
    public static Set<String> capabilitiesFor(String mode) {
        if (MINIMAL.equals(normalize(mode))) {
            // 极简要能跑命令、能改文件，因此仍需 write 类别；
            // 真正的收窄由 allowsTool 的工具白名单完成
            return Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ, ToolRegistry.CAP_WRITE);
        }
        return Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ, ToolRegistry.CAP_WRITE);
    }

    /** 该模式下是否允许某个工具（在能力类别过滤之后再做一层收窄）。 */
    public static boolean allowsTool(String mode, String toolName) {
        if (!MINIMAL.equals(normalize(mode))) {
            return true;
        }
        return toolName != null && MINIMAL_TOOLS.contains(toolName);
    }

    /**
     * 模式对应的补充指令；标准模式返回 null（不注入）。
     *
     * <p>注入位置在技能/记忆之后：它描述的是「本轮怎么干活」，
     * 与用户当前指令冲突时应让位。
     */
    public static String instruction(String mode) {
        return switch (normalize(mode)) {
            case PTC -> """
                    本轮请使用「程序化调用」方式工作：把多步操作组合成一段脚本一次执行，\
                    而不是逐条调用工具、每步都等一次结果。
                    优先把「读多个文件 / 批量改写 / 连续查询后汇总」这类任务写成一个可运行的脚本\
                    （如 bash、python 或项目已有语言），一次拿到全部结果再继续。
                    只有当某一步的结果必须用来决定下一步、且无法预先写成条件分支时才单独调用工具。
                    脚本要能被复核：包含必要的错误处理，并在输出里标明每一步做了什么。""";
            case MINIMAL -> """
                    本轮请使用「极简」方式工作：只使用最基础的工具完成核心任务，\
                    不要试图联网检索、连接远程机器或调用记忆等高阶能力。
                    目标是尽快得出可验证的结果，过程中的辅助性步骤可以省略。""";
            case CREATIVE -> """
                    本轮请使用「创造」方式工作：遇到现有工具做不好的环节，\
                    鼓励你自己写脚本或小程序来补足，并把它们跑起来验证效果。
                    如果某种做法被证明有效且以后还会用到，请把它沉淀成可复用的脚本文件放进工作区，\
                    并在回复里说明它放在哪里、怎么再次使用。""";
                // 标准：不加额外指令，模型按默认系统提示与用户要求行事
            default -> null;
        };
    }
}
