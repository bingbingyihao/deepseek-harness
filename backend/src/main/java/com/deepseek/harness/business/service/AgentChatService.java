package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.common.BizException;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Agent 对话页的业务编排：新建对话 / 列会话 / 读会话 / 删除会话。
 *
 * <h2>它只做「编排」，不做「判定」和「执行」</h2>
 *
 * <ul>
 *   <li>权限判定 → {@link AgentAccessService}（唯一入口，不要在这里另写一份）；</li>
 *   <li>实际生成 → {@code ChatStreamService#streamForAgent}（复用既有 SSE 链路）；</li>
 *   <li>会话落库 → {@code SessionService#createForAgent}。</li>
 * </ul>
 *
 * <p>这样切的好处：<b>本类的每个方法开头都是同一句 {@code requireUsable}</b>，
 * 一眼就能看出「哪条路径还没有校验」。若把判定散进来，就要逐个方法去读中间几行才能确认。
 *
 * <h2>为什么「清空会话记录」用删除而不是清消息</h2>
 *
 * <p>Agent 对话页的「清空会话记录」对用户的心智是「这些对话我不要了」。
 * 管理模式的「清空消息」保留会话与工作区（因为那是项目目录里的产物）；
 * 而 Agent 会话的工作目录是<b>为这次对话单独建的</b>，留着空目录只会越攒越多。
 * 因此这里提供真正删除（软删除，与老功能一致：消息保留在库里，删错了还能从后台找回）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentChatService {

    private final AgentService agentService;
    private final AgentAccessService accessService;
    private final SessionService sessionService;
    private final AgentWorkspaceService agentWorkspaceService;
    private final AgentBootstrapService bootstrapService;
    private final MessageService messageService;
    private final ProviderService providerService;
    private final DeepSeekClient deepSeekClient;

    /** 该会话的元信息（Agent 页进入时需要：标题、工作区路径、是否只读）。 */
    public record ChatSessionView(SessionVO session, boolean readOnly) {}

    /**
     * 当前用户能打开的 Agent 列表（对话页左侧栏）。
     *
     * <p>管理员额外能看到<b>全部已下架/草稿</b>的 Agent 吗？<b>不</b>：
     * 这里只回「他能对话的」，管理员要体验别人的 Agent 用
     * {@link #getAgentForPreview}，两件事分开——
     * 把全部 Agent 塞进对话页侧栏会让管理员打开页面就面对几十个条目，
     * 而他的实际诉求通常是「刚刚那个我改过的，看看现在什么样」。
     */
    public List<Agent> listUsableAgents(Long userId) {
        // 直接返 VO 会丢掉「技能解析」这一步；侧栏只需要 id/名字/头像/简介，
        // 但用 VO 更安全（不会把 systemPrompt 这类不该给使用者看的字段漏出去）。
        // 因此这里返回实体但由 Controller 转成精简 VO —— 见 AgentChatController#agents。
        List<Agent> agents = accessService.listUsable(userId).stream()
                .map(vo -> agentService.findById(vo.getId()))
                .filter(java.util.Objects::nonNull)
                .toList();
        return agents;
    }

    /**
     * 取一个 Agent 供<b>管理员预览</b>：放宽「必须是发布态 + 有授权」，但只放宽这两道。
     *
     * <p>使用场景：管理员在后台改完技能/权限/提示词，想知道跑起来什么效果。
     * 没有这条路径的话，他只能等发布之后、以某个被授权账号的身份去看——
     * 而那时配置已经生效，改错的代价已经付出去了。
     *
     * <p><b>为什么仍然要求 agent 存在</b>：预览不是「凭空造一个」，而是「看这一个」。
     *
     * <p><b>为什么不做成「谁都能看草稿」</b>：草稿是作者的半成品，
     * 对其他人（哪怕只是看）也不该可见；只有创建者本人与平台管理员例外。
     *
     * @param isAdmin 调用方是否已确认是管理员（身份来自 AuthFilter，可信）
     * @throws BizException 404 Agent 不存在；403 非管理员却想预览非自己的 Agent
     */
    public Agent getAgentForPreview(Long userId, Long agentId, boolean isAdmin) {
        return accessService.requireUsable(userId, agentId, isAdmin);
    }

    /**
     * 把一个会话转成 Agent，并**自动补全**成能直接用的样子。
     *
     * <h2>这一步做什么</h2>
     *
     * <ol>
     *   <li>建出 Agent（名称/模型/权限由 {@code AgentService} 从会话推导）；</li>
     *   <li>把会话工作目录里的文件复制进 Agent 主目录（当作知识库的补充材料）；</li>
     *   <li>让模型读一遍对话，生成这个 Agent 的 README；</li>
     *   <li>让模型挑出它真正需要的工具，写进 {@code allowedTools}。</li>
     * </ol>
     *
     * <h2>为什么这些要自动做</h2>
     *
     * <p>不自动做的话，用户转完得到的是个空壳：没有说明、没有工具白名单，
     * 进对话页问什么都答不好。要让它可用，用户得自己写文档、自己一个个勾工具——
     * 门槛高到大多数人不会做，Agent 也就「鸡肋」了。
     *
     * <h2>失败策略：补全是尽力而为，绝不影响转出</h2>
     *
     * <p>模型不可用 / 超时 / 返回格式异常时，Agent 仍然正常创建，只是少了 README
     * 与工具建议。把辅助步骤做成必经步骤，会让一次网络抖动导致整个转出失败——
     * 那是用户完全无法理解的结果。
     *
     * @param userId 当前用户
     * @param sessionId 源会话（必须属于自己的普通会话）
     * @param name 可选名称
     * @return 新建的 Agent（已尽量补全）
     */
    /** 无进度回调的版本（同步调用用）。 */
    public com.deepseek.harness.business.pojo.vo.AgentVO createFromSessionEnriched(
            Long userId, Long sessionId, String name) {
        return createFromSessionEnriched(userId, sessionId, name, (step, percent) -> {});
    }

    /** 带进度回调的版本（异步任务用）。 */
    public com.deepseek.harness.business.pojo.vo.AgentVO createFromSessionEnriched(
            Long userId, Long sessionId, String name, AgentTaskTracker.Progress progress) {
        // 1) 建出主记录（此时主目录也已由 AgentService 初始化）
        com.deepseek.harness.business.pojo.vo.AgentVO created = agentService.createFromSession(userId, sessionId, name);
        Long agentId = created.getId();
        if (agentId == null) {
            return created;
        }

        progress.step("正在复制会话产物到知识库", 30);
        // 2) 复制会话产物到知识库（用户「在会话里做出的东西」跟着 Agent 走）
        try {
            ChatSession session = sessionService.findSession(sessionId);
            if (session != null && session.getWorkspaceId() != null) {
                String dir = sessionService.workspacePathOf(session.getWorkspaceId());
                if (dir != null && !dir.isBlank()) {
                    agentWorkspaceService.copyIntoKnowledge(agentId, dir);
                }
            }
        } catch (Exception e) {
            log.warn("复制会话文件到 Agent {} 失败（不影响创建）: {}", agentId, e.getMessage());
        }

        progress.step("正在让模型生成说明文档", 50);
        // 3) 让模型补全 README 与工具建议
        try {
            enrichWithModel(userId, sessionId, agentId);
        } catch (Exception e) {
            log.warn("为 Agent {} 自动生成说明失败（不影响创建）: {}", agentId, e.getMessage());
        }

        // 重新读一次：enrich 可能更新了 allowedTools
        Agent fresh = agentService.findById(agentId);
        return fresh == null ? created : com.deepseek.harness.business.pojo.vo.AgentVO.of(fresh);
    }

    /**
     * 用模型生成 README 并挑工具。
     *
     * <p>两次独立的模型调用：写文档时模型倾向于把工具全列上，
     * 而挑工具需要的是「克制」，合并成一次会让它顺手把整张表都写上。
     */
    private void enrichWithModel(Long userId, Long sessionId, Long agentId) {
        Agent agent = agentService.findById(agentId);
        if (agent == null) {
            return;
        }
        String transcript = transcriptOf(sessionId);
        if (transcript.isBlank()) {
            // 没有可读的对话内容（空会话）：不生成，留一份默认 README 即可
            return;
        }
        List<String> toolNames = bootstrapService.availableToolNames();
        String trimmed = bootstrapService.trimTranscript(transcript);

        // 复用当前用户的模型配置：他转出 Agent 时用的就是这套模型
        DeepSeekClient.Endpoint endpoint = providerService.resolveEndpoint(userId);

        // --- README ---
        boolean wrote = false;
        try {
            String prompt = bootstrapService.buildReadmePrompt(agent.getName(), trimmed, toolNames);
            String text = deepSeekClient.completeOnce(endpoint, List.of(Map.of("role", "user", "content", prompt)), 90);
            if (text != null && !text.isBlank()) {
                wrote = agentWorkspaceService.writeAgentFile(agentId, "README.md", text.trim() + "\n");
            }
        } catch (Exception e) {
            log.warn("生成 Agent {} 的 README 失败: {}", agentId, e.getMessage());
        }

        // --- 工具建议 ---
        List<String> picked = List.of();
        try {
            String prompt = bootstrapService.buildToolPickPrompt(agent.getName(), trimmed, toolNames);
            String raw = deepSeekClient.completeOnce(endpoint, List.of(Map.of("role", "user", "content", prompt)), 60);
            // 与真实注册表核对：模型编造的工具名直接丢弃（否则会静默失效）
            picked = bootstrapService.sanitizeToolNames(raw);
        } catch (Exception e) {
            log.warn("为 Agent {} 挑选工具失败: {}", agentId, e.getMessage());
        }

        // 写回 allowedTools（只在挑到东西时才写，避免把已有的配置清空）
        if (!picked.isEmpty()) {
            try {
                Agent patch = agentService.findById(agentId);
                if (patch != null) {
                    patch.setAllowedTools(com.deepseek.harness.business.pojo.vo.AgentJson.writeNames(picked));
                    agentService.updateFromBootstrap(patch);
                }
            } catch (Exception e) {
                log.warn("写回 Agent {} 的工具清单失败: {}", agentId, e.getMessage());
            }
        }
        log.info("已为 Agent {} 自动补全：README={}，工具 {} 个", agentId, wrote, picked.size());
    }

    /**
     * 取会话正文（用于喂给模型）。
     *
     * <p>只取 user / assistant 的正文，跳过工具调用等结构化消息——
     * 那些对「这个 Agent 是干什么的」没有帮助，还会占掉大量字符。
     */
    private String transcriptOf(Long sessionId) {
        try {
            List<com.deepseek.harness.business.pojo.vo.MessageVO> messages = messageService.listBySession(sessionId);
            StringBuilder sb = new StringBuilder();
            for (var m : messages) {
                String role = m.getRole();
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    continue;
                }
                String content = m.getContent();
                if (content == null || content.isBlank()) {
                    continue;
                }
                sb.append("user".equals(role) ? "用户：" : "助手：")
                        .append(content.trim())
                        .append("\n\n");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("读取会话 {} 的消息失败: {}", sessionId, e.getMessage());
            return "";
        }
    }

    /** 某个 Agent 下我的会话列表。 */
    public List<SessionVO> listSessions(Long userId, Long agentId) {
        return listSessions(userId, agentId, false);
    }

    /**
     * 同上，允许管理员预览非发布态的 Agent。
     *
     * <p>注意列表内容仍然是 {@code user_id = 当前用户}：管理员的「体验」用的是
     * 他自己的会话，<b>不会</b>看到被授权用户聊了什么（那是审计的职责，不是这里的）。
     */
    public List<SessionVO> listSessions(Long userId, Long agentId, boolean isAdmin) {
        accessService.requireUsable(userId, agentId, isAdmin);
        return sessionService.listByAgent(userId, agentId);
    }

    /**
     * 新建对话：自动在 Agent 目录下建独立子目录。
     *
     * <p>一次建一个目录而不是「共用 agent 目录」：用户常同时开两个话题，
     * 共用目录会让两边的产物互相覆盖；而且删除单个会话时的清理边界也没法界定。
     */
    public ChatSessionView createSession(Long userId, Long agentId) {
        return createSession(userId, agentId, false);
    }

    /**
     * 同上，允许管理员为非发布态 Agent 开新对话（用于体验）。
     *
     * <p>为什么管理员要能开新对话而不是只看历史：草稿/刚改完的 Agent 可能一条记录都没有，
     * 「看空列表」无法验证任何东西。他必须能从零问一句。
     */
    public ChatSessionView createSession(Long userId, Long agentId, boolean isAdmin) {
        Agent agent = accessService.requireUsable(userId, agentId, isAdmin);
        SessionVO session = sessionService.createForAgent(userId, agentId, null);
        // 只有「被授权使用者 + 非发布态」才是只读；创建者与管理员可以正常用
        boolean readOnly = !agent.isPublished() && !isAdmin && !accessService.isOwner(userId, agent);
        return new ChatSessionView(session, readOnly);
    }

    /**
     * 读取会话详情（含「是否只读」：Agent 已下架时转只读）。
     *
     * <p>只读的语义是「能看历史，不能继续生成」：用户自己的对话内容不该被拿掉。
     */
    public ChatSessionView getSession(Long userId, Long agentId, Long sessionId) {
        return getSession(userId, agentId, sessionId, false);
    }

    /**
     * 同上，允许管理员预览非发布态 Agent 的会话。
     *
     * <p>只读判定与 {@code prepareSend} 保持完全一致的三类身份：
     * 创建者本人 / 管理员 → 可继续；被授权使用者 → 只有 published 可继续。
     * 两处若不一致，界面会出现「输入框能打字但发出去被 409」这种自相矛盾的状态。
     */
    public ChatSessionView getSession(Long userId, Long agentId, Long sessionId, boolean isAdmin) {
        Agent agent = accessService.requireUsable(userId, agentId, isAdmin);
        ChatSession session = sessionService.findSession(sessionId);
        // 双重校验：既属于这个 Agent，又属于当前用户（见 AgentAccessService 的说明）
        accessService.requireSession(userId, agentId, session);
        boolean privileged = isAdmin || accessService.isOwner(userId, agent);
        boolean readOnly = !agent.isPublished() && !privileged;
        return new ChatSessionView(sessionService.get(userId, sessionId), readOnly);
    }

    /**
     * 发消息前的最后一道校验，返回本次要用的 Agent / 技能 / 默认模型。
     *
     * <p>为什么把「能发消息」的判断集中在这里，而不是 Controller 里各写一份：
     * 发消息是本功能里唯一的<b>写 + 花钱</b>操作（调模型要计费、能跑工具），
     * 它的拦截条件最多（登录态、授权、状态、会话归属），最需要放在一处看清楚。
     *
     * @throws BizException 404 会话/Aent 不存在或不归你；409 Agent 已下架（只读）
     */
    public SendContext prepareSend(Long userId, Long agentId, Long sessionId) {
        return prepareSend(userId, agentId, sessionId, false);
    }

    /**
     * 同上，但允许调用方声明「当前用户是管理员」。
     *
     * <h2>为什么管理员要能对非发布态 Agent 发消息</h2>
     *
     * <p>后台的「体验」按钮如果在发消息这一步被 409 拦下，那它就只是个摆设：
     * 管理员能打开页面、看见空对话，却问不出一句话。而「配好之后跑一遍看看」
     * 正是他改配置的唯一验证手段——尤其对草稿态 Agent，他<b>必须</b>先试，
     * 才敢发布给别人。
     *
     * <p>这与「下架 = 停止服务」不冲突：下架约束的是<b>使用者</b>，
     * 而管理员此时的身份是<b>维护者</b>，不是使用者。他看到的对话也仍然只是自己的
     * （会话按 user_id 隔离），不会读到任何被授权用户的记录。
     *
     * <h2>为什么仍然不能读别人的会话</h2>
     *
     * <p>{@link AgentAccessService#requireSession} 有两道判据（agent_id + user_id），
     * 管理员这条豁免<b>只放宽</b>「Agent 状态」，<b>不动</b>会话归属。
     * 因此他能体验、但看不到别人聊了什么——排查内容问题请用后台的会话管理（那里有审计）。
     *
     * @param isAdmin 调用方是否已确认当前用户是管理员（身份来自 AuthFilter，可信）
     */
    public SendContext prepareSend(Long userId, Long agentId, Long sessionId, boolean isAdmin) {
        Agent agent = accessService.requireUsable(userId, agentId, isAdmin);
        ChatSession session = sessionService.findSession(sessionId);
        accessService.requireSession(userId, agentId, session);
        // 只读判定要区分「谁在问」：
        //   - 创建者本人：草稿与下架都能继续对话。若草稿态不能对话，
        //     「用户把自己的会话转成 Agent、先自己用用看」这条路就走不通了
        //     （他必须等 admin 发布，而发布是跨用户授权动作，与他自用无关）。
        //   - 管理员：同上，且他还要替别人的 Agent 试效果（草稿/下架态）。
        //   - 被授权使用者：只有 published 才能对话；archived 转只读。
        boolean privileged = isAdmin || accessService.isOwner(userId, agent);
        if (!agent.isPublished() && !privileged) {
            // 下架后已有会话转只读：能看历史，不能继续生成。
            // 用 409 而不是 403：这不是「你没权限」，而是「这个 Agent 现在不提供服务了」，
            // 前端据此提示「该 Agent 已停止服务，你仍可查看历史对话」。
            throw new BizException(409, "该 Agent 已停止服务，你仍可查看历史对话，但不能继续对话");
        }
        return new SendContext(agent, resolveSkillsQuietly(agent));
    }

    /** 发消息上下文：Agent 实体 + 已复核的技能清单。 */
    public record SendContext(Agent agent, List<Skill> skills) {}

    /** 删除会话（软删除；连同其工作目录一起清理）。 */
    public void deleteSession(Long userId, Long agentId, Long sessionId) {
        accessService.requireUsable(userId, agentId);
        ChatSession session = sessionService.findSession(sessionId);
        accessService.requireSession(userId, agentId, session);
        // 走管理模式的同一个删除入口：软删除 + 清理工作区（那里已处理「只清 Agent 目录」的判据）
        sessionService.deleteWithWorkspaceCleanup(userId, sessionId);
        log.info("用户 {} 删除 Agent {} 的会话 {}", userId, agentId, sessionId);
    }

    /**
     * 解析技能；失败时返回空列表而不是抛异常。
     *
     * <p>技能是「增强项」：读不到就不注入，不该让整轮对话起不来
     * （与 {@code ChatStreamService#injectMemories} 的容错方向一致）。
     */
    private List<Skill> resolveSkillsQuietly(Agent agent) {
        try {
            return agentService.resolveSkills(agent);
        } catch (Exception e) {
            log.warn("解析 Agent {} 的技能失败，本次不注入任何技能: {}", agent.getId(), e.getMessage());
            return List.of();
        }
    }
}
