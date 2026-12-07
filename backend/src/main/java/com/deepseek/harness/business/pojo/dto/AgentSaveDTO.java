package com.deepseek.harness.business.pojo.dto;

import java.util.List;
import lombok.Data;

/**
 * Agent 新增/更新请求体。
 *
 * <p><b>更新语义</b>：本 DTO 用「区分『没传』与『传了空』」的方式表达部分更新。
 * 之所以不像 {@code ProviderSaveDTO} 那样「null 即不改」就够，是因为这里有两个
 * 业务上必须能表达「清空」的字段：
 *
 * <ul>
 *   <li>{@link #skillIds}：把技能从「有」改成「没有」，传空数组；
 *       若用 null 表示不改，就永远清不掉技能；</li>
 *   <li>{@link #toolNames}：同上，且 {@code clearTools=true} 表示恢复成「不限制」。</li>
 * </ul>
 *
 * <p>因此约定：<b>字段为 null = 不修改</b>；<b>列表/字符串传了非 null 值（哪怕是空的）= 覆盖</b>。
 * 这一条与前端「表单整份提交」的用法天然一致，也不会出现「想清空却清不掉」。
 *
 * <p>{@code userId} 刻意<b>不</b>出现在这里：归属只由服务端按登录态写入，
 * 接受请求体里的 userId 等于允许伪造归属（与 {@code SkillService#create} 的理由相同）。
 */
@Data
public class AgentSaveDTO {

    /** 名称（必填）。 */
    private String name;

    /** 头像 emoji（可空，服务端给个默认）。 */
    private String avatar;

    /** 简介。 */
    private String description;

    /** 角色提示（注入 system 消息）。 */
    private String systemPrompt;

    /** 能力上限，合法值见 Permissions；null = 不改（新建时用默认「只读」）。 */
    private String permission;

    /** 允许注入的技能 id；null = 不改，空数组 = 清空（不注入任何技能）。 */
    private List<Long> skillIds;

    /**
     * 允许的工具名；null = 不改，空数组 = 一个都不给。
     *
     * <p>与 {@link #clearTools} 配合：想恢复成「不限制」必须显式传 {@code clearTools=true}
     * 而不是「传 null」——因为 null 已经被「不改」占用。
     */
    private List<String> toolNames;

    /** 是否解除工具限制（恢复成「按权限全量放行」）。仅当 toolNames 为 null 时生效。 */
    private Boolean clearTools;

    /** 默认模型名；null = 不改，空串 = 清空（跟随使用者当前提供商）。 */
    private String defaultModel;
}
