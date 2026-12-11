package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.AgentGrantMapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.AgentGrant;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Agent 的访问控制：<b>「这个人能不能用这个 Agent」的唯一判定处</b>。
 *
 * <h2>为什么单独一个类，而不是散在 Controller 与 ChatService 里</h2>
 *
 * <p>Agent 的授权判断有 4 个入口（列表、建会话、发消息、读历史），
 * 每个入口各写一遍必然漂移——这正是本项目上一轮会话隔离踩过的坑：
 * 「列表过滤了但详情没过滤」，界面上完全看不出来，但拿着 id 直接请求就能读别人的数据。
 *
 * <p>因此这里提供三种粒度，所有入口都必须经过其中之一：
 *
 * <ul>
 *   <li>{@link #requireUsable} —— 「我能不能打开它」：发布态 + 有授权；</li>
 *   <li>{@link #requireSession} —— 「这个会话是不是我的、且属于这个 Agent」：双重校验；</li>
 *   <li>{@link #effectivePermission} —— 「这次对话实际能用到多大权限」：取更严的那个。</li>
 * </ul>
 *
 * <h2>一律 404，不 403</h2>
 *
 * <p>与 {@code Ownership#assertOwned} 的既有约定一致：403 等于承认「这个 Agent / 会话存在，
 * 只是不给你用」，可以据此枚举 id。
 *
 * <h2>fail-closed 的三处</h2>
 *
 * <ol>
 *   <li>{@code userId == null}（没有登录身份）→ 一律拒绝，<b>不</b>退化成「不过滤」。
 *       这与 {@code Ownership} 的 null 语义不同，是刻意的：Ownership 的 null 服务于
 *       内部无身份链路（后台统计），而本类是面向登录用户的访问控制，没有那个场景。</li>
 *   <li>Agent 状态不是 published → 拒绝（草稿/已下架都不能开新对话）。</li>
 *   <li>权限解析失败 → 取「禁止」，绝不回落「全部允许」。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentAccessService {

    private final AgentMapper agentMapper;
    private final AgentGrantMapper grantMapper;
    private final AgentService agentService;

    // ------------------------------------------------------------------
    // 1. 「我能不能打开它」
    // ------------------------------------------------------------------

    /**
     * 校验「当前用户可以使用该 Agent」；不满足则 404/403。
     *
     * <p>判定顺序刻意是「先状态、后授权」还是反过来，其实都不影响安全性，
     * 但选「先看状态」有一个好处：下架/草稿的 Agent 对所有人（包括创建者自己以外的授权用户）
     * 都给出同一句「不可用」，不泄漏「你本来是被授权的」。
     *
     * <p>例外：<b>创建者本人</b>在草稿态下可以通过本方法，因为「自己预览一下效果」
     * 是合理的 —— 但这个例外<b>不</b>放开给被授权用户（见 {@link #isOwnerOrAdmin}）。
     *
     * @param userId 当前登录用户；null → 401
     * @param agentId Agent id
     * @return Agent 实体（调用方通常还要用它的配置）
     */
    public Agent requireUsable(Long userId, Long agentId) {
        return requireUsable(userId, agentId, false);
    }

    /**
     * 同上，但允许调用方声明「当前用户是管理员」。
     *
     * <h2>为什么管理员需要这个重载</h2>
     *
     * <p>管理员的职责包括「看这个 Agent 跑起来是什么样」：他改了技能、调了权限、
     * 准备发布给别人，都要先确认效果。若把他按普通被授权用户对待，
     * 他将<b>无法打开任何不是自己创建的 Agent</b>（走 {@code /agent/{id}} 会 404），
     * 也就失去了唯一的验证手段——只能靠猜。
     *
     * <h2>为什么 isAdmin 由调用方传，而不是本类自己判断</h2>
     *
     * <p>本服务不持有登录上下文，拿不到角色。硬要在这里查库判断角色，
     * 会让「能不能打开一个 Agent」变成一次额外的用户表查询，
     * 也会把「admin 前缀下的接口天然是 admin」这条既有约定拆散。
     * 因此由 Controller 传入——它那里的身份来自 {@code AuthFilter}，是可信的。
     *
     * <p><b>注意</b>：这条豁免只放宽「状态与授权」两道门（草稿/下架也能打开），
     * <b>不放宽</b>「能不能对话」——发消息仍走 {@code AgentChatService#prepareSend}，
     * 那里对非创建者要求 published。管理员想看效果就用自建的 Agent，
     * 或者等发布后再看；否则「下架」对他就不成立了（下架的含义正是停止服务）。
     *
     * @param isAdmin 调用方是否已确认当前用户是管理员
     */
    public Agent requireUsable(Long userId, Long agentId, boolean isAdmin) {
        if (userId == null) {
            throw new BizException(401, "未登录或登录已过期，请重新登录");
        }
        Agent agent = agentService.require(agentId);
        // 创建者 / 管理员：可以在草稿与下架状态下打开（用于预览与排障）
        if (isAdmin || isOwnerOrAdmin(userId, agent)) {
            return agent;
        }
        if (!agent.isPublished()) {
            // 对授权用户而言，未发布 == 不存在。用 404 而不是 403 避免泄漏状态。
            throw new BizException(404, "Agent 不存在: " + agentId);
        }
        if (!hasGrant(agentId, userId)) {
            throw new BizException(404, "Agent 不存在: " + agentId);
        }
        return agent;
    }

    /**
     * 本次请求是否只允许「只读」：<b>Agent 已下架</b>时已有会话转只读。
     *
     * <p>为什么需要它：下架意味着「不再提供服务」，但如果直接把已有会话也关掉，
     * 用户会连历史都读不了——那既不友好也不合理（他的对话内容是他自己的）。
     * 折中：能看，不能继续生成。见 {@code AgentChatController#send} 的前置判断。
     */
    public boolean isReadOnly(Long agentId) {
        Agent agent = agentService.findById(agentId);
        return agent == null || !agent.isPublished();
    }

    /**
     * 是否为该 Agent 的创建者或管理员（这类人可以越过授权与状态判断）。
     *
     * <p>「管理员」的判定<b>不在这里</b>：本服务不持有登录上下文，无法可靠地知道谁是 admin。
     * 因此这里只判「创建者」；管理员的特权由调用方（Controller，已由 AuthFilter 保证
     * {@code /admin/**} 是 admin）自行叠加。写在这里容易让人误以为「传个 userId 就自动是 admin」。
     */
    public boolean isOwner(Long userId, Agent agent) {
        return userId != null && agent != null && userId.equals(agent.getUserId());
    }

    /** 内部用：创建者本人（管理员特权不在此判断，见 {@link #isOwner} 的说明）。 */
    private boolean isOwnerOrAdmin(Long userId, Agent agent) {
        return isOwner(userId, agent);
    }

    // ------------------------------------------------------------------
    // 2. 「这个会话是不是我的、且属于这个 Agent」
    // ------------------------------------------------------------------

    /**
     * 校验会话归属：<b>既属于这个 Agent，又属于当前用户</b>。任一不符 → 404。
     *
     * <p>为什么要两条一起判，而不是「先查会话再看 agent_id 对不对」：
     *
     * <ul>
     *   <li>只判 user_id：用户在管理模式创建的同 id 会话可能被误开（两个界面的会话混在一起）；</li>
     *   <li>只判 agent_id：同一个 Agent 发布给多人时，A 能拿 id 直接读 B 的对话内容。</li>
     * </ul>
     *
     * <p>两条同时成立才放行，与 {@code MessageController} 每个入口都先
     * {@code sessionService.require(userId, sessionId)} 的做法是同一思路的加强版。
     *
     * @param session 已经查出来的会话实体（调用方一般刚从库里取到）
     * @throws BizException 404：不属于当前用户，或不属于这个 Agent
     */
    public void requireSession(Long userId, Long agentId, ChatSession session) {
        if (session == null) {
            throw new BizException(404, "会话不存在");
        }
        if (userId == null) {
            // 面向登录用户的接口：没有身份一律拒绝，不退化成「不过滤」
            throw new BizException(401, "未登录或登录已过期，请重新登录");
        }
        boolean sameAgent = agentId != null && agentId.equals(session.getAgentId());
        boolean sameOwner = userId.equals(session.getUserId());
        if (!sameAgent || !sameOwner) {
            // 两种不符合并成同一句文案：分开说会泄漏「这条会话存在，只是不是你的」
            throw new BizException(404, "会话不存在");
        }
    }

    // ------------------------------------------------------------------
    // 3. 「这次对话实际能用到多大权限」
    // ------------------------------------------------------------------

    /**
     * 计算本次对话的有效权限：{@code min(Agent 上限, 使用者自身默认权限)}。
     *
     * <p><b>方向只能是「取更严」，绝不能取更宽</b>：把 Agent 发布给一个默认「禁止」的用户，
     * 不该因为 Agent 写着「全部允许」就让他获得写权限；反过来，
     * 一个权限很宽的用户打开「只读」Agent，也应当被收窄到只读。
     *
     * <p>「更严」的判定复用 {@link Permissions#capabilitiesFor} 的类别集合：
     * 四档权限的可能力类别天然是层层包含的（禁止 ⊂ 只读 ⊂ Ask ⊂ 全部允许），
     * 因此「类别集合更小」就等于「更严」，不需要再维护一张顺序表
     * （维护顺序表反而容易在将来加档位时漏改）。
     *
     * @param agentPermission Agent 的能力上限
     * @param userPermission 使用者自身默认权限
     * @return 两者中更严的一个；任一侧非法 → 退化为「禁止」（fail-closed）
     */
    public String effectivePermission(String agentPermission, String userPermission) {
        if (!Permissions.isValid(agentPermission) || !Permissions.isValid(userPermission)) {
            // 脏值不猜：直接禁止。读不到配置时「多给点权限」是最危险的默认值。
            log.warn("权限取值非法（agent={}, user={}），本次按禁止处理", agentPermission, userPermission);
            return Permissions.FORBIDDEN;
        }
        Set<String> agentCaps = Permissions.capabilitiesFor(agentPermission);
        Set<String> userCaps = Permissions.capabilitiesFor(userPermission);
        // 取「类别集合更小」的那一侧。相等时取 agent 的（语义上「Agent 说了算」，
        // 结果一样所以不影响行为，只是让日志里的来源更明确）。
        if (agentCaps.containsAll(userCaps)) {
            // Agent 的能力是使用者的超集 → 收窄到使用者（更严）
            return userPermission;
        }
        if (userCaps.containsAll(agentCaps)) {
            // 使用者的能力是 Agent 的超集 → 收窄到 Agent（更严）
            return agentPermission;
        }
        // 理论上到不了这里（四档是线性包含关系）。真到了说明 Permissions 的档位设计变了，
        // 此时选静态上更保守的一档：按「禁止」处理，并留一条 warn 供排查。
        log.warn("权限档位非包含关系（agent={} user={}），无法取 min，按禁止处理；请检查 Permissions 的档位定义", agentPermission, userPermission);
        return Permissions.FORBIDDEN;
    }

    // ------------------------------------------------------------------
    // 授权读写
    // ------------------------------------------------------------------

    /** 该用户是否被授权使用该 Agent。 */
    public boolean hasGrant(Long agentId, Long userId) {
        if (agentId == null || userId == null) {
            return false;
        }
        Long count = grantMapper.selectCount(new LambdaQueryWrapper<AgentGrant>()
                .eq(AgentGrant::getAgentId, agentId)
                .eq(AgentGrant::getUserId, userId));
        return count != null && count > 0;
    }

    /** 被授权的用户 id 列表（管理端展示用）。 */
    public List<Long> grantedUserIds(Long agentId) {
        if (agentId == null) {
            return List.of();
        }
        return grantMapper
                .selectList(new LambdaQueryWrapper<AgentGrant>()
                        .eq(AgentGrant::getAgentId, agentId)
                        .orderByAsc(AgentGrant::getId))
                .stream()
                .map(AgentGrant::getUserId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
    }

    /**
     * 授予一批用户使用权限（幂等：已存在的忽略）。
     *
     * @param operatorId 操作人 id（记入 {@code granted_by}，出问题能查到是谁加的）
     */
    public void grant(Long agentId, List<Long> userIds, Long operatorId) {
        if (agentId == null || userIds == null || userIds.isEmpty()) {
            return;
        }
        Set<Long> unique = new LinkedHashSet<>(userIds);
        unique.remove(null);
        for (Long userId : unique) {
            try {
                // 语义是「已存在就当作成功」——重复发布/重复授权不该报错。
                // 此前靠 MySQL 的 INSERT IGNORE 一步完成；为了让 H2 兜底模式
                // （harness.db.type=h2）也能跑，改成「正常插入 + 捕获唯一键冲突」，
                // 两种库的行为完全一致，也不依赖任何一方的专有话法。
                AgentGrant grant = new AgentGrant();
                grant.setAgentId(agentId);
                grant.setUserId(userId);
                grant.setGrantedBy(operatorId);
                grantMapper.insert(grant);
            } catch (DuplicateKeyException e) {
                // 唯一键 (agent_id, user_id) 已存在：正是期望的结果，不算失败
                log.debug("用户 {} 已有 Agent {} 的使用权限，跳过", userId, agentId);
            } catch (Exception e) {
                // 单个失败不该中断整批：其余人的授权仍应成功，失败的那条留日志
                log.warn("为用户 {} 授予 Agent {} 使用权限失败: {}", userId, agentId, e.getMessage());
            }
        }
    }

    /**
     * 用给定名单<b>覆盖</b>现有授权（名单里没有的会被收回）。
     *
     * <p>先删后插而不是「算差集」：授权行数通常是个位数到几十，
     * 算差集要两次查询加一次比对，代码更长且更容易写错方向（删错人比多删人严重）。
     */
    public void replaceGrants(Long agentId, List<Long> userIds, Long operatorId) {
        if (agentId == null) {
            return;
        }
        grantMapper.delete(new LambdaQueryWrapper<AgentGrant>().eq(AgentGrant::getAgentId, agentId));
        grant(agentId, userIds, operatorId);
    }

    /** 收回某个用户的使用权限。 */
    public void revoke(Long agentId, Long userId) {
        if (agentId == null || userId == null) {
            return;
        }
        grantMapper.delete(new LambdaQueryWrapper<AgentGrant>()
                .eq(AgentGrant::getAgentId, agentId)
                .eq(AgentGrant::getUserId, userId));
    }

    // ------------------------------------------------------------------
    // 「我能用哪些 Agent」（对话页首页）
    // ------------------------------------------------------------------

    /**
     * 当前用户可打开的 Agent 列表 = <b>被授权的已发布 Agent</b> + <b>自己创建的（含草稿）</b>。
     *
     * <p>为什么要合并两类：创建者需要能在同一个页面看到自己刚建的草稿（否则建完就找不到了），
     * 而被授权用户只看得到发布给他们的那些。<b>只有创建者能在草稿态下打开</b>
     * （由 {@link #requireUsable} 的 owner 例外保证），因此这里把草稿混进来不会越权。
     *
     * <p>已下架（archived）的<b>不</b>出现在这里：它的语义就是「不再提供」。
     * 但创建者要能管理它，所以那条路径走 {@code AgentService#listMine}（管理端/我创建的）。
     */
    public List<AgentVO> listUsable(Long userId) {
        if (userId == null) {
            return List.of();
        }
        // 1) 授权给我的已发布 Agent
        List<Long> grantedIds =
                grantMapper.selectList(new LambdaQueryWrapper<AgentGrant>().eq(AgentGrant::getUserId, userId)).stream()
                        .map(AgentGrant::getAgentId)
                        .filter(java.util.Objects::nonNull)
                        .distinct()
                        .toList();
        List<Agent> result = new ArrayList<>();
        if (!grantedIds.isEmpty()) {
            try {
                result.addAll(agentMapper.selectList(new LambdaQueryWrapper<Agent>()
                        .in(Agent::getId, grantedIds)
                        .eq(Agent::getStatus, Agent.STATUS_PUBLISHED)
                        .orderByDesc(Agent::getUpdatedAt)));
            } catch (Exception e) {
                log.warn("读取已授权 Agent 列表失败: {}", e.getMessage());
            }
        }
        // 2) 我自己创建的（草稿也要能看到，否则建完就找不到了）
        try {
            List<Agent> mine = agentMapper.selectList(new LambdaQueryWrapper<Agent>()
                    .eq(Agent::getUserId, userId)
                    .ne(Agent::getStatus, Agent.STATUS_ARCHIVED)
                    .orderByDesc(Agent::getUpdatedAt));
            Set<Long> seen = new LinkedHashSet<>();
            result.forEach(a -> seen.add(a.getId()));
            for (Agent agent : mine) {
                // 已授权的那批里如果也有自己创建的（自己建给自己用），不要重复出现
                if (seen.add(agent.getId())) {
                    result.add(agent);
                }
            }
        } catch (Exception e) {
            log.warn("读取自己创建的 Agent 失败: {}", e.getMessage());
        }
        return result.stream().map(agent -> AgentVO.of(agent, null, true)).toList();
    }
}
