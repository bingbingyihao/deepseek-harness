package com.deepseek.harness.business.service;

import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.dto.AgentPublishDTO;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.common.BizException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent 的发布 / 下架 / 授权编排。
 *
 * <h2>为什么它单独存在，而不是塞进 AgentService</h2>
 *
 * <p>{@code AgentService} 依赖 {@code AgentAccessService} 做技能归属校验吗？不依赖。
 * 但 {@code AgentAccessService} <b>依赖</b> {@code AgentService}（要读 Agent 实体）。
 * 若把发布逻辑写进 {@code AgentService}，它就要反过来依赖 {@code AgentAccessService}，
 * 构成构造环。Boot 虽然能用延迟注入绕过，但那会让「谁依赖谁」变得难以阅读。
 *
 * <p>更实际的理由：发布是一个<b>多步且需要事务</b>的动作（改状态 + 增删授权行），
 * 与「单条配置的读写」不是一类操作，混在一个类里既不好测也不好看。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentPublishService {

    private final AgentMapper agentMapper;
    private final AgentService agentService;
    private final AgentAccessService accessService;
    private final AgentWorkspaceService agentWorkspaceService;
    /** 用于取作者最近的会话目录（发布时同步知识库）。 */
    private final SessionService sessionService;

    /**
     * 发布：把状态置为 published，并按 {@link AgentPublishDTO} 调整授权名单。
     *
     * <p>整个动作在一个事务里：状态改了但授权没进去，用户会看到「发布了但没人能打开」；
     * 反过来授权进去了但状态没变，则是「有授权却进不去」。两者都很难排查。
     *
     * @param operatorId 操作人（记入授权表的 granted_by）
     * @param isAdmin 是否管理员（管理员可发布别人的 Agent）
     * @throws BizException 404：不是自己的 Agent 且不是管理员
     */
    @Transactional
    public AgentVO publish(Long operatorId, boolean isAdmin, Long agentId, AgentPublishDTO dto) {
        Agent agent = agentService.requireForEdit(operatorId, isAdmin, agentId);
        // 发布前再校验一次名称等必填项：草稿阶段允许存不完整，但发布出去的必须是可用的
        if (agent.getName() == null || agent.getName().isBlank()) {
            throw new BizException(400, "发布前请先填写 Agent 名称");
        }
        List<Long> userIds = dto == null ? null : dto.getUserIds();
        boolean replace = dto != null && Boolean.TRUE.equals(dto.getReplace());

        if (replace) {
            // 覆盖语义：名单里没有的会被收回（含「传空数组 = 收回全部」）
            accessService.replaceGrants(agent.getId(), userIds, operatorId);
        } else if (userIds != null && !userIds.isEmpty()) {
            // 追加语义：只加不减
            accessService.grant(agent.getId(), userIds, operatorId);
        }

        // 发布前把「作者当前工作区里的成果」补进 Agent 知识库。
        //
        // 为什么在发布这个动作上做：用户的心智是「我把这个东西做成 Agent 发布给别人」，
        // 那些在会话里做出来的规范/模板/脚本应当跟着 Agent 走。若只在转出时复制一次，
        // 作者后来又聊出新的东西时知识库就停在旧版本了——每次发布都同步一次最直观。
        //
        // 尽力而为：复制失败绝不阻止发布（发布本身是权限动作，与文件无关）。
        try {
            String ownerDir = resolveOwnerWorkspace(agent);
            if (ownerDir != null) {
                int copied = agentWorkspaceService.copySessionFilesToAgentDir(agent.getId(), ownerDir);
                if (copied > 0) {
                    log.info("发布 Agent {} 时同步了 {} 个文件到知识库", agent.getId(), copied);
                }
            }
        } catch (Exception e) {
            log.warn("发布 Agent {} 时同步知识库失败（不影响发布）: {}", agent.getId(), e.getMessage());
        }

        agent.setStatus(Agent.STATUS_PUBLISHED);
        agentMapper.updateById(agent);
        int count = accessService.grantedUserIds(agent.getId()).size();
        log.info("Agent {}「{}」已发布，当前授权 {} 人（操作人 {}）", agent.getId(), agent.getName(), count, operatorId);
        return AgentVO.of(agent);
    }

    /**
     * 找「作者最近的会话工作目录」，用于把成果同步进知识库。
     *
     * <p>为什么取「最近一条」而不是全部：Agent 通常是从某一个会话沉淀出来的，
     * 那一条就是它的来源。把作者所有会话的产物都搬进来会混入无关内容，
     * 反而让 Agent 的行为难以预期。
     *
     * <p>找不到（作者还没聊过 / 数据缺失）返回 null，调用方跳过复制。
     */
    private String resolveOwnerWorkspace(Agent agent) {
        if (agent.getUserId() == null) {
            // 系统内置 Agent（user_id 为 null）没有「作者的会话」，跳过
            return null;
        }
        try {
            return sessionService.latestWorkspacePathOfUser(agent.getUserId());
        } catch (Exception e) {
            log.debug("读取作者最近工作区失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 下架：不再对新用户开放，已有会话转只读。
     *
     * <p><b>为什么不删授权行</b>：下架是「暂停提供」，不是「收回权限」。
     * 重新上架时不该要求操作者把名单再填一遍；而只读判定看的是
     * {@code agent.status}（见 {@code AgentAccessService#isReadOnly}），
     * 因此留着授权行不会导致已下架的 Agent 还能开新对话。
     */
    @Transactional
    public AgentVO archive(Long operatorId, boolean isAdmin, Long agentId) {
        Agent agent = agentService.requireForEdit(operatorId, isAdmin, agentId);
        agent.setStatus(Agent.STATUS_ARCHIVED);
        agentMapper.updateById(agent);
        log.info("Agent {}「{}」已下架（操作人 {}）", agent.getId(), agent.getName(), operatorId);
        return AgentVO.of(agent);
    }

    /**
     * 退回草稿（重新上架前的中间态，也用于「先别发布，我再改改」）。
     *
     * <p>与下架的区别只在语义与前端展示：草稿是「还没准备好」，下架是「曾经提供、现在停了」。
     * 两者的访问控制行为一致（都不能开新对话）。
     */
    @Transactional
    public AgentVO unpublish(Long operatorId, boolean isAdmin, Long agentId) {
        Agent agent = agentService.requireForEdit(operatorId, isAdmin, agentId);
        agent.setStatus(Agent.STATUS_DRAFT);
        agentMapper.updateById(agent);
        log.info("Agent {}「{}」已退回草稿（操作人 {}）", agent.getId(), agent.getName(), operatorId);
        return AgentVO.of(agent);
    }

    /** 单独收回某人的使用权限（不改状态，用于「只把 A 踢掉」）。 */
    public void revoke(Long operatorId, boolean isAdmin, Long agentId, Long userId) {
        agentService.requireForEdit(operatorId, isAdmin, agentId);
        accessService.revoke(agentId, userId);
        log.info("已收回用户 {} 对 Agent {} 的使用权限（操作人 {}）", userId, agentId, operatorId);
    }
}
