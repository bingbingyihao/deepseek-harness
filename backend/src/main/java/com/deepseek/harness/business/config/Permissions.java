package com.deepseek.harness.business.config;

import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.List;
import java.util.Set;

/**
 * 会话权限策略的唯一定义处（fail-closed）。
 *
 * <p>只接受四种合法值；未知/空值一律按「禁止」处理（不提供任何工具能力），
 * 杜绝因接口直传或库内脏数据导致写工具被静默放行。更新配置与会话权限时
 * 先用 {@link #isValid(String)} 做白名单校验。
 */
public final class Permissions {

    /** 禁止：无任何工具能力。 */
    public static final String FORBIDDEN = "禁止";
    /** 只读：info + read。 */
    public static final String READ_ONLY = "只读";
    /** 自动（Ask）：写类工具执行前需用户逐次批准。 */
    public static final String ASK = "自动（Ask）";
    /** 全部允许：放行全部工具且无需审批。 */
    public static final String ALLOW_ALL = "全部允许";

    /** 全部合法取值（与前端下拉选项一致）。 */
    public static final Set<String> VALID_VALUES = Set.of(FORBIDDEN, READ_ONLY, ASK, ALLOW_ALL);

    /** 下拉展示顺序。 */
    public static final List<String> ORDERED_VALUES = List.of(ASK, READ_ONLY, ALLOW_ALL, FORBIDDEN);

    private Permissions() {}

    /** 是否为合法的权限取值。 */
    public static boolean isValid(String permission) {
        return permission != null && VALID_VALUES.contains(permission);
    }

    /** Ask 模式下写类工具需逐次批准。 */
    public static boolean requiresAsk(String permission) {
        return ASK.equals(permission);
    }

    /**
     * 权限 → 允许的工具类别：禁止 / 未知 → 无；只读 → info+read；
     * 自动（Ask）/ 全部允许 → info+read+write（Ask 的审批门控见 ChatStreamService）。
     */
    public static Set<String> capabilitiesFor(String permission) {
        if (READ_ONLY.equals(permission)) {
            return Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ);
        }
        if (ASK.equals(permission) || ALLOW_ALL.equals(permission)) {
            return Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ, ToolRegistry.CAP_WRITE);
        }
        // fail-closed：禁止 与任何未知/空值都不暴露工具
        return Set.of();
    }
}
