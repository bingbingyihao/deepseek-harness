package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.AgentGrantMapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.dto.AgentSaveDTO;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.AgentGrant;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.AgentJson;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent 定义的增删改查。
 *
 * <h2>本类负责什么、不负责什么</h2>
 *
 * <ul>
 *   <li><b>负责</b>：把一条 Agent 配置读写正确，包括「技能归属校验」这道写入门槛；</li>
 *   <li><b>不负责</b>：谁能打开它对话（← {@code AgentAccessService}）、
 *       会话怎么建（← {@code AgentChatService}）。</li>
 * </ul>
 *
 * <p>这样切开的原因：CRUD 的失败模式是「数据写歪了」，授权的失败模式是「越权」。
 * 混在一个类里，改 CRUD 时很容易顺手把一道校验删掉而无人察觉。
 *
 * <h2>归属与写权限</h2>
 *
 * <p>所有写操作只允许<b>创建人自己</b>（或 admin）执行。判断统一走 {@link #requireForEdit}，
 * 不属于自己时返回 404 而不是 403 —— 与 {@code Ownership#assertOwned} 的既有约定一致：
 * 403 会泄漏「这条 Agent 存在，只是不是你的」。
 *
 * <p>系统内置 Agent（{@code user_id IS NULL}）只有 admin 能改：
 * 它的语义是「平台交付给所有人的」，被某个普通用户改掉会影响一批人。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentService {

    /** 新建时的默认头像（列表里不至于空着，也省前端判断）。 */
    private static final String DEFAULT_AVATAR = "🤖";

    /** 名称长度上限（与库里 varchar(100) 对齐，但留余量避免刚好卡边界）。 */
    private static final int MAX_NAME_LEN = 60;

    private final AgentMapper agentMapper;
    private final AgentGrantMapper grantMapper;
    private final SkillService skillService;

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    /** 我创建的 Agent（含草稿与已下架）。 */
    public List<AgentVO> listMine(Long userId) {
        if (userId == null) {
            return List.of();
        }
        LambdaQueryWrapper<Agent> wrapper =
                new LambdaQueryWrapper<Agent>().eq(Agent::getUserId, userId).orderByDesc(Agent::getUpdatedAt);
        return withGrantCount(agentMapper.selectList(wrapper));
    }

    /**
     * 全部 Agent（仅 admin）。
     *
     * <p>管理端要能维护「系统内置」与别人的 Agent，因此这里<b>必须由调用方保证调用者是 admin</b>
     * （{@code AgentController} 里做角色判断）。把角色判断放在 Controller 而不是这里，
     * 是为了让本方法保持「纯查询」的可测性；但代价是——新增调用点时别忘记那道判断。
     */
    public List<AgentVO> listAll() {
        LambdaQueryWrapper<Agent> wrapper = new LambdaQueryWrapper<Agent>().orderByDesc(Agent::getUpdatedAt);
        return withGrantCount(agentMapper.selectList(wrapper));
    }

    /** 取一条 Agent；不存在返回 null（调用方自行决定 404 文案）。 */
    public Agent findById(Long id) {
        return id == null ? null : agentMapper.selectById(id);
    }

    /**
     * 取一条 Agent，不存在则 404。
     *
     * <p>注意这里<b>不做归属校验</b>：它被运行期链路复用（那里已经通过授权表确认过权限）。
     * 面向「编辑」的调用请用 {@link #requireForEdit}。
     */
    public Agent require(Long id) {
        if (id == null) {
            throw new BizException(400, "缺少 Agent id");
        }
        Agent agent = agentMapper.selectById(id);
        if (agent == null) {
            throw new BizException(404, "Agent 不存在: " + id);
        }
        return agent;
    }

    /**
     * 取一条 Agent 并校验「当前用户能否编辑它」。
     *
     * @param userId 当前登录用户；{@code null} 表示没有身份（内部链路），此时不做归属校验
     * @param isAdmin 是否管理员（只有管理员能改系统内置与他人创建的 Agent）
     */
    public Agent requireForEdit(Long userId, boolean isAdmin, Long id) {
        Agent agent = require(id);
        if (userId == null) {
            // 内部链路：不做归属校验（与 Ownership 的 null 语义一致）
            return agent;
        }
        if (isAdmin) {
            return agent;
        }
        if (!userId.equals(agent.getUserId())) {
            // 404 而不是 403：不泄漏「这条 Agent 存在」这一事实
            throw new BizException(404, "Agent 不存在: " + id);
        }
        return agent;
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    /** 新建 Agent（草稿态；发布走 {@code AgentPublishService}）。 */
    public AgentVO create(Long userId, AgentSaveDTO dto) {
        if (userId == null) {
            // 没有登录身份就不能建：否则会写出一条「谁都改不了」的无主 Agent
            throw new BizException(401, "请先登录");
        }
        Agent agent = new Agent();
        agent.setUserId(userId);
        agent.setStatus(Agent.STATUS_DRAFT);
        agent.setAvatar(DEFAULT_AVATAR);
        applySave(agent, dto, userId);
        validate(agent);
        agentMapper.insert(agent);
        log.info("用户 {} 新建 Agent {}「{}」", userId, agent.getId(), agent.getName());
        return AgentVO.of(agent);
    }

    /** 更新 Agent（只有创建人或 admin）。 */
    public AgentVO update(Long userId, boolean isAdmin, Long id, AgentSaveDTO dto) {
        Agent agent = requireForEdit(userId, isAdmin, id);
        applySave(agent, dto, agent.getUserId() == null ? userId : agent.getUserId());
        validate(agent);
        agentMapper.updateById(agent);
        return AgentVO.of(agent);
    }

    /**
     * 删除 Agent（连同授权行；历史会话保留，但会因 Agent 不存在而不可再发消息）。
     *
     * <p>两步写入放在一个事务里：只删掉定义、授权行还在，会留下一批「指向不存在 Agent」
     * 的授权记录；反过来只删授权、定义还在，则是「发布了但谁都打不开」。
     * 两者都不会报错，只会让人对着列表反复怀疑自己是不是点错了。
     */
    @Transactional
    public void delete(Long userId, boolean isAdmin, Long id) {
        Agent agent = requireForEdit(userId, isAdmin, id);
        agentMapper.deleteById(agent.getId());
        grantMapper.delete(new LambdaQueryWrapper<AgentGrant>().eq(AgentGrant::getAgentId, agent.getId()));
        log.info("用户 {} 删除了 Agent {}「{}」", userId, id, agent.getName());
    }

    // ------------------------------------------------------------------
    // 运行期使用的读取（技能解析 + 归属校验）
    // ------------------------------------------------------------------

    /**
     * 解析该 Agent 允许注入的技能，<b>并逐个复核归属</b>。
     *
     * <p><b>为什么运行时还要再校验一次归属</b>：保存时的校验挡的是「配错」，
     * 挡不住「事后改库把别人的技能 id 塞进来」。技能指令是直接注入 system 提示的文本，
     * 一旦能借别人的技能往对话里灌指令，就等于绕过所有 agent 的隔离。
     *
     * <p>判定「可用」的标准是<b>技能属于 Agent 创建者</b>或<b>属于平台内置</b>
     * （{@code user_id IS NULL}）。使用者自己的技能<b>不</b>参与：
     * 那样 Agent 的行为会随使用者变化，"发布的成品"这个语义就不成立了。
     *
     * <p>不属于的 id 会被静默丢弃并记一条 warn，而不是整轮对话报错：
     * 配置漂移是运维问题，不该让用户正在进行的对话直接失败。
     *
     * @return 实际可注入的技能（按 id 升序；空列表表示不注入任何技能）
     */
    public List<Skill> resolveSkills(Agent agent) {
        List<Long> ids = AgentJson.parseIds(agent.getAllowedSkills());
        if (ids.isEmpty()) {
            return List.of();
        }
        List<Skill> found;
        try {
            found = skillService.listByIds(ids);
        } catch (Exception e) {
            log.warn("读取 Agent {} 的技能失败，本次不注入任何技能: {}", agent.getId(), e.getMessage());
            return List.of();
        }
        Set<Long> dropped = new LinkedHashSet<>();
        List<Skill> usable = new ArrayList<>();
        for (Skill skill : found) {
            Long owner = skill.getUserId();
            boolean ownOfCreator = owner != null && owner.equals(agent.getUserId());
            boolean builtin = owner == null;
            if (ownOfCreator || builtin) {
                usable.add(skill);
            } else {
                dropped.add(skill.getId());
            }
        }
        if (!dropped.isEmpty()) {
            log.warn(
                    "Agent {} 引用了不属于其创建者({})的技能 {}，已忽略（请检查 agent.allowed_skills 是否被手工改过）",
                    agent.getId(),
                    agent.getUserId(),
                    dropped);
        }
        // 配置里写了但库里已经不存在的 id 也提示一下：这类漂移只能靠日志发现
        Set<Long> foundIds = found.stream().map(Skill::getId).collect(Collectors.toSet());
        List<Long> missing = ids.stream().filter(i -> !foundIds.contains(i)).toList();
        if (!missing.isEmpty()) {
            log.warn("Agent {} 引用的技能 {} 已不存在，已忽略", agent.getId(), missing);
        }
        return usable;
    }

    /**
     * 该 Agent 是否对工具做了显式限制。
     *
     * <p>{@code null} = 不限制。空数组（解析出空列表）= 限制成「一个都不给」，此时返回 true。
     */
    public boolean restrictsTools(Agent agent) {
        String raw = agent.getAllowedTools();
        return raw != null && !raw.isBlank();
    }

    /** 允许的工具名集合（仅在 {@link #restrictsTools} 为 true 时有意义）。 */
    public Set<String> allowedToolNames(Agent agent) {
        return new java.util.LinkedHashSet<>(AgentJson.parseNames(agent.getAllowedTools()));
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 把 DTO 应用到实体（区分「不修改」与「覆盖成空」）。
     *
     * @param ownerId 用于校验技能归属的「Agent 创建者」——新建时就是当前用户，
     *                更新时是 Agent 原本的创建人（admin 改别人的 Agent 也不能借用自己技能）
     */
    private void applySave(Agent agent, AgentSaveDTO dto, Long ownerId) {
        if (dto.getName() != null) {
            agent.setName(dto.getName().trim());
        }
        if (dto.getAvatar() != null) {
            String avatar = dto.getAvatar().trim();
            agent.setAvatar(avatar.isEmpty() ? DEFAULT_AVATAR : avatar);
        }
        if (dto.getDescription() != null) {
            agent.setDescription(dto.getDescription().trim());
        }
        if (dto.getSystemPrompt() != null) {
            agent.setSystemPrompt(dto.getSystemPrompt().trim());
        }
        if (dto.getPermission() != null) {
            String permission = dto.getPermission().trim();
            if (!Permissions.isValid(permission)) {
                // 白名单校验：非法值一律拒绝，绝不「当作没填」——
                // 静默忽略会让人以为设置生效了，实际跑的还是旧权限。
                throw new BizException(400, "非法的能力上限: " + dto.getPermission());
            }
            agent.setPermission(permission);
        }
        if (dto.getSkillIds() != null) {
            List<Long> ids = dto.getSkillIds().stream()
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            assertSkillsUsable(ids, ownerId);
            agent.setAllowedSkills(AgentJson.writeIds(ids));
        }
        // 工具：toolNames 非 null = 覆盖；否则看 clearTools 是否要求解除限制
        if (dto.getToolNames() != null) {
            List<String> names = dto.getToolNames().stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList();
            agent.setAllowedTools(AgentJson.writeNames(names));
        } else if (Boolean.TRUE.equals(dto.getClearTools())) {
            agent.setAllowedTools(null);
        }
        if (dto.getDefaultModel() != null) {
            String model = dto.getDefaultModel().trim();
            agent.setDefaultModel(model.isEmpty() ? null : model);
        }
    }

    /**
     * 技能写入门槛：只接受「创建者自己的」或「平台内置的」技能 id。
     *
     * <p>不满足就拒绝保存（400 而不是静默丢弃）：这是用户在表单里能看到的操作，
     * 静默丢弃会让他以为「勾上了」，跑起来却看不到效果。
     * 与运行期 {@link #resolveSkills} 的「静默丢弃」方向不同，是因为场景不同：
     * 这里是配置动作（可以要求改对），那里是正在进行的对话（不能中途失败）。
     */
    private void assertSkillsUsable(List<Long> ids, Long ownerId) {
        if (ids.isEmpty()) {
            return;
        }
        List<Skill> found = skillService.listByIds(ids);
        Map<Long, Skill> byId = found.stream().collect(Collectors.toMap(Skill::getId, Function.identity()));
        List<Long> missing = ids.stream().filter(id -> !byId.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw new BizException(400, "技能不存在: " + missing);
        }
        List<Long> foreign = new ArrayList<>();
        for (Long id : ids) {
            Skill skill = byId.get(id);
            Long owner = skill.getUserId();
            boolean ok = owner == null || owner.equals(ownerId);
            if (!ok) {
                foreign.add(id);
            }
        }
        if (!foreign.isEmpty()) {
            // 不列出技能名：那会泄漏「别人有一个叫 xxx 的技能」
            throw new BizException(400, "只能选择自己创建或平台内置的技能，非法技能 id: " + foreign);
        }
    }

    private void validate(Agent agent) {
        if (agent.getName() == null || agent.getName().isBlank()) {
            throw new BizException(400, "请填写 Agent 名称");
        }
        if (agent.getName().length() > MAX_NAME_LEN) {
            throw new BizException(400, "Agent 名称过长（最多 " + MAX_NAME_LEN + " 字）");
        }
        // 权限空值按最保守的「只读」兜底：漏填不该变成「全部允许」
        if (agent.getPermission() == null || agent.getPermission().isBlank()) {
            agent.setPermission(Permissions.READ_ONLY);
        }
        if (!Permissions.isValid(agent.getPermission())) {
            throw new BizException(400, "非法的能力上限: " + agent.getPermission());
        }
    }

    /** 批量补「被授权人数」（管理列表用，避免逐行 count）。 */
    private List<AgentVO> withGrantCount(List<Agent> agents) {
        if (agents == null || agents.isEmpty()) {
            return List.of();
        }
        List<Long> ids = agents.stream().map(Agent::getId).toList();
        Map<Long, Long> counts;
        try {
            counts =
                    grantMapper
                            .selectList(new LambdaQueryWrapper<AgentGrant>().in(AgentGrant::getAgentId, ids))
                            .stream()
                            .collect(Collectors.groupingBy(AgentGrant::getAgentId, Collectors.counting()));
        } catch (Exception e) {
            // 统计失败不该让列表整页空白：这只是一个「已发布给 N 人」的展示数字
            log.warn("统计 Agent 授权人数失败，本次不展示该数字: {}", e.getMessage());
            counts = Map.of();
        }
        List<AgentVO> out = new ArrayList<>(agents.size());
        for (Agent agent : agents) {
            AgentVO vo = AgentVO.of(agent);
            vo.setGrantCount(counts.getOrDefault(agent.getId(), 0L).intValue());
            out.add(vo);
        }
        return out;
    }
}
