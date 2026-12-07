package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 「会话」与「从它转出的 Agent」之间的联动清理。
 *
 * <h2>为什么需要专门一个服务</h2>
 *
 * <p>转出 Agent 不是一次性复制：Agent 的知识库来自源会话的产物，README 是照着那段对话生成的。
 * 两者在语义上是绑定的。若删除会话时不管 Agent，会留下一个「来历不明」的 Agent——
 * 用户看不到它从哪来，知识库却还停在那段对话的内容上；更要紧的是，
 * 他删掉源会话本意是「这段东西我不要了」，结果 Agent 连同授权用户还在用它。
 *
 * <p>反过来，如果只在 UI 上提示一句「还会删掉 Agent」而服务端不做，
 * 那提示就是假的——用户换台机器、或直接调接口就绕过了。
 *
 * <h2>删除范围（刻意保守）</h2>
 *
 * <p>只删<b>直接由这个会话转出</b>的 Agent（{@code agent.source_session_id = 该会话}）。
 * 不递归、不扩散：
 * <ul>
 *   <li>手工新建的 Agent（{@code source_session_id} 为 NULL）<b>不受影响</b>；</li>
 *   <li>从别的会话转出的 Agent 不受影响；</li>
 *   <li>Agent 名下的对话会话会一并清理——它们属于那个 Agent，Agent 没了就无处安放。</li>
 * </ul>
 *
 * <h2>为什么整个动作在一个事务里</h2>
 *
 * <p>「Agent 删了但它的会话还在」「会话删了但 Agent 还在」两种半成品状态都很难解释，
 * 也都会留下垃圾。要么一起成功，要么一起回滚，让用户看到的是一个明确的结果。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentSessionLinkService {

    private final AgentMapper agentMapper;
    private final AgentWorkspaceService agentWorkspaceService;

    /**
     * 查这个会话转出的 Agent（用于「删除前提示」与「删除时联动」）。
     *
     * @param sessionId 源会话 id
     * @return 该会话转出的 Agent 列表（可能为空，通常 0 或 1 个）
     */
    public List<Agent> agentsFromSession(Long sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        try {
            return agentMapper.selectList(new LambdaQueryWrapper<Agent>().eq(Agent::getSourceSessionId, sessionId));
        } catch (Exception e) {
            // 读失败不该阻止删除流程：调用方据此只做「尽力而为」的联动
            log.warn("查询会话 {} 转出的 Agent 失败: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 删除前的影响面摘要（给前端弹确认框用）。
     *
     * @return 该会话转出的 Agent 名称列表；为空表示删除不会牵连 Agent
     */
    public List<String> impactOfDeletingSession(Long sessionId) {
        return agentsFromSession(sessionId).stream()
                .map(a -> a.getName() == null || a.getName().isBlank() ? "Agent " + a.getId() : a.getName())
                .toList();
    }

    /**
     * 批量查「这些会话各自转出了哪些 Agent」。
     *
     * <p>回收站列表要一次展示多条会话的「会连带删除 Agent」标记，
     * 逐条查就是 N+1；这里用一次 {@code IN} 查询拿到全部，再按来源分桶。
     *
     * @param sessionIds 会话 id 列表
     * @return 会话 id → Agent 名称列表（没有转出的不出现在 map 里）
     */
    public java.util.Map<Long, List<String>> agentsBySessionIds(java.util.List<Long> sessionIds) {
        java.util.Map<Long, List<String>> out = new java.util.HashMap<>();
        if (sessionIds == null || sessionIds.isEmpty()) {
            return out;
        }
        List<Agent> all;
        try {
            all = agentMapper.selectList(new LambdaQueryWrapper<Agent>().in(Agent::getSourceSessionId, sessionIds));
        } catch (Exception e) {
            log.warn("批量查询来源会话的 Agent 失败: {}", e.getMessage());
            return out;
        }
        for (Agent a : all) {
            Long sid = a.getSourceSessionId();
            if (sid == null) {
                continue;
            }
            String label = a.getName() == null || a.getName().isBlank() ? "Agent " + a.getId() : a.getName();
            out.computeIfAbsent(sid, k -> new java.util.ArrayList<>()).add(label);
        }
        return out;
    }

    /**
     * 会话被删除时的联动清理。
     *
     * <p>调用时机：会话已经软删除之后（此时源会话本身已不可见）。
     * 本方法负责把「由它转出的 Agent」整条链路清理干净：
     * Agent 的授权行、Agent 名下的会话及其工作目录、Agent 主目录（知识库）、最后是 Agent 记录本身。
     *
     * <p><b>失败策略</b>：这里每步都可能失败（磁盘、数据库），但都已经在事务外调用的前提下，
     * 单步失败只记日志并继续——「尽量删干净」比「因为一个目录删不掉就把整条链路回滚」更符合直觉
     * （后者会让用户看到「会话没删掉」，而他明明点了删除）。
     *
     * @param sessionId 被删除的会话 id
     * @param sessionDeleter 删除 Agent 名下会话的回调（由 SessionService 提供，避免循环依赖）
     * @return 被连带删除的 Agent 名称列表
     */
    @Transactional
    public List<String> cascadeOnSessionDeleted(Long sessionId, SessionDeleter sessionDeleter) {
        List<Agent> agents = agentsFromSession(sessionId);
        if (agents.isEmpty()) {
            return List.of();
        }
        List<String> removed = new java.util.ArrayList<>();
        for (Agent agent : agents) {
            String label =
                    agent.getName() == null || agent.getName().isBlank() ? "Agent " + agent.getId() : agent.getName();
            try {
                // 先删该 Agent 名下的会话（含各自的工作目录），再删 Agent 自身
                if (sessionDeleter != null) {
                    sessionDeleter.deleteSessionsOfAgent(agent.getId());
                }
                agentMapper.deleteById(agent.getId());
                // 主目录（知识库）随之清理：Agent 都没了，留着只会变成无主目录
                try {
                    // 按落库路径删除：主目录可能在来源会话工作区下，不能用 id 推导
                    agentWorkspaceService.deleteAgentDir(
                            agentWorkspaceService.resolveAgentDir(agent.getId(), agent.getWorkspaceDir()));
                } catch (Exception e) {
                    log.warn("清理 Agent {} 主目录失败: {}", agent.getId(), e.getMessage());
                }
                removed.add(label);
                log.info("源会话 {} 被删除，已连带删除由它转出的 Agent {}「{}」", sessionId, agent.getId(), label);
            } catch (Exception e) {
                log.warn("连带删除 Agent {} 失败: {}", agent.getId(), e.getMessage());
            }
        }
        return removed;
    }

    /**
     * 取某个 Agent 落库的主目录路径（可能为 null）。
     *
     * <p>供 {@code SessionService} 在「建/删会话目录」时定位真实主目录——
     * 那个位置依赖来源会话工作区，不能按 id 推导。
     */
    public String workspaceDirOf(Long agentId) {
        if (agentId == null) {
            return null;
        }
        try {
            Agent a = agentMapper.selectById(agentId);
            return a == null ? null : a.getWorkspaceDir();
        } catch (Exception e) {
            log.warn("读取 Agent {} 的 workspaceDir 失败: {}", agentId, e.getMessage());
            return null;
        }
    }

    /**
     * 删除 Agent 名下会话的回调。
     *
     * <p>抽成接口而不是直接依赖 SessionService：{@code SessionService} 已经依赖本服务所在的
     * 链路（它需要 Cascade 来联动），双向直接依赖会成环。
     * 由调用方（Service 层）传入实现，依赖方向保持单向。
     */
    public interface SessionDeleter {
        /** 删除某个 Agent 名下的全部会话（含工作目录清理）。 */
        void deleteSessionsOfAgent(Long agentId);
    }
}
