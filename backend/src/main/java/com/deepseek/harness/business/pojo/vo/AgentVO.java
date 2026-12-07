package com.deepseek.harness.business.pojo.vo;

import com.deepseek.harness.business.pojo.entity.Agent;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;

/**
 * Agent 视图对象。
 *
 * <h2>为什么 skillIds / toolNames 是 List 而不是原样透出 JSON 字符串</h2>
 *
 * <p>库里存的是 JSON 文本（{@code allowed_skills}），但让前端自己 {@code JSON.parse}
 * 一个「后端定义的字段」是坏做法：格式一变，前后端就要同时发版。
 * 在这层拆成 {@code List<Long>} / {@code List<String>}，
 * 序列化交给 Jackson，前端拿到的就是数组。
 *
 * <h2>为什么不回 allowedTools 的「null 语义」给前端</h2>
 *
 * <p>{@code allowedTools == null}（不限制）与 {@code 空数组}（一个都不给）语义相反，
 * 直接下发 {@code null} 前端只能靠猜。这里用 {@link #toolsRestricted} 把区别显式化：
 * 前端看到 {@code toolsRestricted=false} 就当「不限制」，不必理解 null 的特殊含义。
 */
@Data
public class AgentVO {

    private Long id;

    private String name;

    private String avatar;

    private String description;

    private String systemPrompt;

    /** 能力上限（运行时还会与使用者自身权限取更严的那个）。 */
    private String permission;

    /** 允许注入的技能 id 列表（空列表 = 不注入任何技能）。 */
    private List<Long> skillIds;

    /**
     * 允许的工具名列表。
     *
     * <p>仅在 {@link #toolsRestricted} 为 true 时有意义；false 时该字段为空列表，
     * 表示「不额外限制，按权限全量放行」。
     */
    private List<String> toolNames;

    /**
     * 是否对工具做了显式限制（对应库里 {@code allowed_tools} 非 null）。
     *
     * <p>false = 不限制；true = 只允许 {@link #toolNames} 里的那些。
     * 把这个布尔量单独下发，是为了避免前端把「空数组」误读成「全给」或「全不给」。
     */
    private boolean toolsRestricted;

    private String defaultModel;

    /** draft / published / archived。 */
    private String status;

    /**
     * 来源会话 id（从某个会话转出时记录；手工新建为 null）。
     *
     * <p>下发给前端是为了让界面能说清「这个 Agent 是从哪来的」，
     * 以及在删除那个会话时提示「会连带删除这个 Agent」。
     */
    private Long sourceSessionId;

    /** Agent 主目录（知识库）绝对路径；null 表示用全局约定目录。 */
    private String workspaceDir;

    /** 创建人 id；null = 系统内置。 */
    private Long userId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 被授权使用者数量（仅「我创建的」列表里的统计字段，对话页不用）。 */
    private Integer grantCount;

    /** 当前使用者是否可以直接打开它对话（发布态 + 有授权 + 非下架）。 */
    private boolean usable;

    public static AgentVO of(Agent agent) {
        return of(agent, null, false);
    }

    /**
     * 构造视图。
     *
     * @param agent 实体
     * @param skillIds 已解析的技能 id（传 null 时用实体里的原值解析）
     * @param usable 当前使用者是否可用（对话页列表用；管理列表传 false）
     */
    public static AgentVO of(Agent agent, List<Long> skillIds, boolean usable) {
        AgentVO vo = new AgentVO();
        vo.setId(agent.getId());
        vo.setName(agent.getName());
        vo.setAvatar(agent.getAvatar());
        vo.setDescription(agent.getDescription());
        vo.setSystemPrompt(agent.getSystemPrompt());
        vo.setPermission(agent.getPermission());
        vo.setSkillIds(skillIds == null ? AgentJson.parseIds(agent.getAllowedSkills()) : skillIds);
        List<String> tools = AgentJson.parseNames(agent.getAllowedTools());
        vo.setToolNames(tools);
        vo.setToolsRestricted(
                agent.getAllowedTools() != null && !agent.getAllowedTools().isBlank());
        vo.setDefaultModel(agent.getDefaultModel());
        vo.setStatus(agent.getStatus());
        vo.setSourceSessionId(agent.getSourceSessionId());
        vo.setWorkspaceDir(agent.getWorkspaceDir());
        vo.setUserId(agent.getUserId());
        vo.setCreatedAt(agent.getCreatedAt());
        vo.setUpdatedAt(agent.getUpdatedAt());
        vo.setUsable(usable);
        return vo;
    }
}
