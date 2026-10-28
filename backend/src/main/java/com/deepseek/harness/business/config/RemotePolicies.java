package com.deepseek.harness.business.config;

import com.deepseek.harness.business.tool.RemoteRisk;
import java.util.List;
import java.util.Set;

/**
 * 远程命令（服务器命令执行）审批策略的唯一定义处。
 *
 * <p>为什么需要它：会话权限（{@link Permissions}）管的是「本地工具能不能用」，
 * 而远程命令的风险面完全是另一件事——本地改文件点一次「允许」不该顺带放开生产服务器。
 * 因此这里是一条<b>独立</b>的配置：默认最保守（{@link #ASK_EACH} 逐条确认），
 * 用户明确调整后才会放宽，且放宽的只是「审批噪音」，<b>禁止规则（{@link RemoteRisk#isBlocked}）
 * 与主机指纹校验不受任何策略影响</b>——那两条是硬约束，不会因为「统一允许」而消失。
 *
 * <p>为什么默认必须是逐条确认：用户真正会遇到的不是攻击者，而是自己的「审批疲劳」。
 * 默认放宽等于默认让用户失去对生产服务器的最后一道人工关口，
 * 因此放宽必须是显式动作（用户自己到设置里改），而不是开箱即用的行为。
 */
public final class RemotePolicies {

    /** 逐条确认（默认）：每一条远程命令都要用户点「允许 / 我来执行 / 拒绝」。 */
    public static final String ASK_EACH = "逐条确认";

    /** 只读自动：只读类命令（ls/cat/df/systemctl status…）直接执行，变更与高危仍逐条确认。 */
    public static final String AUTO_READ = "只读自动";

    /** 统一允许：除命中禁止规则的命令外，一律直接执行（不再逐条询问）。 */
    public static final String ALLOW_ALL = "统一允许";

    /** 全部合法取值。 */
    public static final Set<String> VALID_VALUES = Set.of(ASK_EACH, AUTO_READ, ALLOW_ALL);

    /** 下拉/单选的展示顺序（由严到松）。 */
    public static final List<String> ORDERED_VALUES = List.of(ASK_EACH, AUTO_READ, ALLOW_ALL);

    private RemotePolicies() {}

    /** 是否为合法的策略取值。 */
    public static boolean isValid(String policy) {
        return policy != null && VALID_VALUES.contains(policy);
    }

    /**
     * 归一化：未知/空值一律回落到最保守的 {@link #ASK_EACH}（fail-closed）。
     *
     * <p>与 {@link Permissions} 的 fail-closed 一致：库内脏数据或接口直传的任意字符串
     * 绝不能被解释成「放宽」，否则一次脏写就把生产服务器的审批关掉了。
     */
    public static String normalize(String policy) {
        return isValid(policy) ? policy : ASK_EACH;
    }

    /**
     * 该策略下，某风险等级的远程命令是否仍需人工确认。
     *
     * <p>规则（由严到松）：
     *
     * <ul>
     *   <li>{@link RemoteRisk#BLOCKED}：<b>永远需要确认</b>。这类命令工具层也会硬拦截不执行，
     *       但仍然要让用户看到并可以选择「我来执行」自行处理——静默失败不如显式告知。
     *   <li>{@link #ALLOW_ALL}：其余一律无需确认。
     *   <li>{@link #AUTO_READ}：只读放行，变更/高危仍需确认。
     *   <li>{@link #ASK_EACH} 与任何未知策略：全部需要确认。
     * </ul>
     *
     * @param policy 当前生效策略（可为 null/脏值，内部会归一化）
     * @param riskLevel 该命令的风险等级（见 {@link RemoteRisk#levelOf}）；未知按「变更」处理
     */
    public static boolean requiresAsk(String policy, String riskLevel) {
        if (RemoteRisk.BLOCKED.equals(riskLevel)) {
            return true;
        }
        String normalized = normalize(policy);
        if (ALLOW_ALL.equals(normalized)) {
            return false;
        }
        if (AUTO_READ.equals(normalized)) {
            // 未知等级（null/空/脏值）按需确认处理，避免把无法判级的命令当作只读放行
            return !RemoteRisk.READ.equals(riskLevel);
        }
        return true;
    }

    /** 该策略是否会对「部分或全部」远程命令免于逐条确认（用于单轮命令数上限与提示文案）。 */
    public static boolean skipsAnyApproval(String policy) {
        return !ASK_EACH.equals(normalize(policy));
    }
}
