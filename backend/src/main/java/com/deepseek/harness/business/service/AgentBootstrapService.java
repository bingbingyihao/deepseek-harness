package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.tool.Tool;
import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 把一个「刚转出来的 Agent」补全成能直接用的样子：生成 README、挑出该给的技能与工具。
 *
 * <h2>为什么要有这一步</h2>
 *
 * <p>用户从会话转出 Agent 时，服务端能推导的只有名称、模型、权限三项
 * （见 {@code AgentService#createFromSession}）。剩下的「它是干什么的、该配什么工具」
 * 需要读一遍那段对话才说得出来——而这正是模型的强项。
 *
 * <p>没有这一步时，用户转完 Agent 得到的是一个「空壳」：没有 README、没有工具白名单，
 * 进到对话页问什么都很笨。要让它好用，用户得自己写说明、自己一个个勾工具，
 * 门槛高到大多数人不会做——这就是「效果鸡肋」的另一半原因。
 *
 * <h2>设计上的两个保守选择</h2>
 *
 * <ol>
 *   <li><b>AI 失败绝不影响转出</b>：这一步是「锦上添花」。模型不可用、超时、
 *       返回格式不对时，Agent 仍然正常创建，只是没有 README——用户可以之后自己写。
 *       把「辅助步骤」做成「必经步骤」会让一次网络抖动导致整个转出失败。</li>
 *   <li><b>工具白名单只从真实注册表里挑</b>：AI 返回的工具名逐个与
 *       {@link ToolRegistry} 核对，不在注册表里的直接丢弃。
 *       否则模型编一个不存在的工具名，就会写进配置、运行期静默失效。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentBootstrapService {

    /** 生成 README 时带上的对话正文上限（字符）：够看清意图，又不会撑爆上下文。 */
    private static final int MAX_TRANSCRIPT_CHARS = 6000;

    /** 最多建议多少个工具（给太多就失去了「受限助手」的意义）。 */
    private static final int MAX_SUGGESTED_TOOLS = 12;

    private final AgentWorkspaceService agentWorkspaceService;
    private final ToolRegistry toolRegistry;

    /**
     * 补全结果。
     *
     * @param readmeGenerated 是否成功写入 README
     * @param suggestedTools 建议的工具名（已与注册表核对过；为空表示没给出建议）
     */
    public record BootstrapResult(boolean readmeGenerated, List<String> suggestedTools) {}

    /**
     * 构造用于生成 README 的提示词。
     *
     * <p>包内可见以便单测断言「对话内容被截断、工具清单被列出」这些细节——
     * 提示词是这条链路里最容易静默退化的部分。
     *
     * @param agentName Agent 名称
     * @param transcript 会话正文（已裁剪）
     * @param toolNames 可选的工具名清单
     */
    String buildReadmePrompt(String agentName, String transcript, List<String> toolNames) {
        StringJoiner tools = new StringJoiner("、");
        toolNames.stream().limit(40).forEach(tools::add);
        return """
                你在帮用户把一个「已经聊出效果的会话」沉淀成可复用的 Agent。

                请根据下面的会话内容，写出这个 Agent 的说明文档（Markdown），要求：
                1. 开头一句话说清「这个 Agent 是干什么的」，紧接着 2-3 句说明它解决什么问题；
                2. 「适用场景」：列出 3-5 条典型用法，每条一句话；
                3. 「工作方式」：说明它一般怎么完成任务（先做什么、再做什么）；
                4. 「推荐工具」：从下面给定的工具清单里挑选它真正需要的，说明各自用途。
                   只能从清单里选，不要编造工具名；
                5. 不要写"本 Agent"以外的客套话，不要输出标题以外的元信息。

                直接输出 Markdown 正文，不要用代码块包裹。

                Agent 名称：%s

                可选工具清单：%s

                会话内容：
                ---
                %s
                ---
                """
                .formatted(agentName == null ? "未命名 Agent" : agentName, tools.toString(), transcript);
    }

    /**
     * 构造「让模型挑工具」的提示词。
     *
     * <p>单独一次调用而不是与 README 合并：模型在「写文档」时列出的工具往往偏多，
     * 而挑工具需要的是「克制」——合并成一次会让它顺手把整张表都列上。
     */
    String buildToolPickPrompt(String agentName, String transcript, List<String> toolNames) {
        StringJoiner names = new StringJoiner("、");
        toolNames.stream().limit(60).forEach(names::add);
        return """
                根据下面这个会话的内容，判断把它做成可复用的 Agent 后，
                **最少需要哪几个工具**才能完成它的典型任务。

                规则：
                - 只从给定清单里选，不要编造；
                - 宁少勿多：能用只读工具完成的，就不要选写操作工具；
                - 最多 %d 个；
                - 只输出工具名，一行一个，不要任何解释。

                Agent 名称：%s

                可选工具清单：%s

                会话内容：
                ---
                %s
                ---
                """
                .formatted(
                        MAX_SUGGESTED_TOOLS, agentName == null ? "未命名 Agent" : agentName, names.toString(), transcript);
    }

    /**
     * 从会话正文里裁剪出用于提示词的部分。
     *
     * <p>只取前 {@link #MAX_TRANSCRIPT_CHARS} 字：一段超长对话塞给模型既慢又贵，
     * 而「这个 Agent 是干什么的」通常在开头几轮就说清楚了。
     */
    String trimTranscript(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        if (text.length() <= MAX_TRANSCRIPT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_TRANSCRIPT_CHARS) + "\n…（对话过长，已截断）";
    }

    /**
     * 把模型返回的工具名与真实注册表核对，丢弃不存在的名字。
     *
     * <p>这一步是必要的防线：模型可能编出不存在的工具名，直接写进配置会变成
     * 「保存成功、运行期该工具不给模型」的静默失效。
     *
     * @param raw 模型输出的原始文本（可能带项目符号、编号、解释）
     * @return 真实存在的工具名（保持注册表顺序，最多 {@link #MAX_SUGGESTED_TOOLS} 个）
     */
    public List<String> sanitizeToolNames(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        java.util.Set<String> known = new java.util.LinkedHashSet<>(toolRegistry.names());
        java.util.Set<String> picked = new java.util.LinkedHashSet<>();
        // 按行取，容忍 "- read_file"、"1. read_file"、反引号包裹等形态
        for (String line : raw.split("\\R")) {
            String cleaned = line.replaceAll("[`*\\-\\d.、)（(]", " ").trim();
            for (String token : cleaned.split("\\s+")) {
                if (known.contains(token)) {
                    picked.add(token);
                }
            }
        }
        // 按注册表顺序输出，保证同一份配置每次结果一致
        List<String> ordered = new ArrayList<>();
        for (String name : known) {
            if (picked.contains(name)) {
                ordered.add(name);
                if (ordered.size() >= MAX_SUGGESTED_TOOLS) {
                    break;
                }
            }
        }
        return ordered;
    }

    /** 当前可选的工具名清单（按注册表顺序）。 */
    public List<String> availableToolNames() {
        return toolRegistry.names();
    }

    /** 工具名 → 用途说明（生成提示词时附上，让模型有判断依据）。 */
    public Map<String, String> toolDescriptions() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : toolRegistry.names()) {
            Tool tool = toolRegistry.get(name);
            out.put(name, tool == null ? "" : tool.description());
        }
        return out;
    }

    /** 技能名清单（生成提示词时可选附上）。 */
    public List<String> skillNames(List<Skill> skills) {
        if (skills == null) {
            return List.of();
        }
        return skills.stream().map(Skill::getName).toList();
    }

    /** Agent 的可读描述（用于提示词里交代「当前已配置了什么」）。 */
    public String describeAgent(Agent agent) {
        if (agent == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("名称：")
                .append(agent.getName() == null ? "未命名" : agent.getName())
                .append('\n');
        if (agent.getDescription() != null && !agent.getDescription().isBlank()) {
            sb.append("简介：").append(agent.getDescription()).append('\n');
        }
        if (agent.getSystemPrompt() != null && !agent.getSystemPrompt().isBlank()) {
            sb.append("角色提示：").append(agent.getSystemPrompt()).append('\n');
        }
        return sb.toString();
    }
}
