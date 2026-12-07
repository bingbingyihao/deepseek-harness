package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.AgentGrantMapper;
import com.deepseek.harness.business.dao.AgentMapper;
import com.deepseek.harness.business.pojo.dto.AgentSaveDTO;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.AgentGrant;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.AgentJson;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.common.BizException;
import java.nio.file.Path;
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

    /**
     * 用于在创建 Agent 时初始化它的主目录（知识库）。
     *
     * <p>依赖方向：本类 → AgentWorkspaceService，后者只依赖 HarnessProperties，不成环。
     */
    private final AgentWorkspaceService agentWorkspaceService;

    /**
     * 从会话转出 Agent 时需要读会话本身。
     *
     * <p>依赖方向：{@code SessionService} 用到了 {@code AgentWorkspaceService}（建目录），
     * 但不依赖本类，因此这里注入它不会成环。
     */
    private final SessionService sessionService;

    /** 转 Agent 时要读「全局默认权限」与「当前模型」，二者都在配置里。 */
    private final ConfigService configService;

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

    /** 无父目录约束的新建：主目录落全局约定目录（手工新建路径）。 */
    public AgentVO create(Long userId, AgentSaveDTO dto) {
        return create(userId, dto, null);
    }

    /**
     * 新建 Agent，并把主目录建在指定父目录下。
     *
     * @param parentDir 主目录的父目录；null 表示落全局约定目录
     */
    public AgentVO create(Long userId, AgentSaveDTO dto, Path parentDir) {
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
        // 建主目录。父目录优先级：
        //   1) 调用方显式指定的 parentDir（从会话转出时传「会话工作区/agent_workspaces」）；
        //   2) 否则用全局约定目录（手工新建）。
        //
        // 只有这一处建目录，因此不会出现「README 在一个目录、会话沙箱在另一个」的重复
        // ——那正是上一版的 bug：Agent 拿不到知识库里的脚本。
        try {
            Path dir = (parentDir != null)
                    ? agentWorkspaceService.agentDirIn(parentDir, agent.getId())
                    : agentWorkspaceService.agentDir(agent.getId());
            agentWorkspaceService.ensureAgentDir(dir, agent.getId(), agent.getName());
            agent.setWorkspaceDir(dir.toString());
            Agent patch = new Agent();
            patch.setId(agent.getId());
            patch.setWorkspaceDir(dir.toString());
            agentMapper.updateById(patch);
        } catch (Exception e) {
            log.warn("初始化 Agent {} 的主目录失败，不影响创建: {}", agent.getId(), e.getMessage());
        }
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

    // ------------------------------------------------------------------
    // 从已有会话「转成 Agent」
    // ------------------------------------------------------------------

    /**
     * 把一个已有会话沉淀成我的 Agent（草稿态，只有自己能用）。
     *
     * <h2>为什么要有这条路径</h2>
     *
     * <p>「Agent」的用户心智是「把我调教好的一个会话固化下来」。
     * 如果只能从空白表单填起，用户得先回想自己这个会话到底用了什么设定、
     * 哪档权限——而这些信息本来就在那条会话上。从会话转出，是让这件事只发生在
     * 「点一下、改个名字」的动作里。
     *
     * <h2>抽什么、不抽什么</h2>
     *
     * <table border="1">
     *   <tr><th>字段</th><th>来源</th><th>理由</th></tr>
     *   <tr><td>name</td><td>用户的入参，缺省用会话标题</td><td>标题通常就是「这个 Agent 干什么」</td></tr>
     *   <tr><td>defaultModel</td><td>会话当前生效的模型</td><td>同一会话里换模型后效果会变，固化当时的模型更可信</td></tr>
     *   <tr><td>permission</td><td>会话级覆盖（若无则取全局默认）</td><td>它反映「这个会话实际被允许做到什么」</td></tr>
     *   <tr><td>systemPrompt</td><td><b>不从会话抽</b></td><td>会话里没有这个字段；用户的历史提问不是提示词</td></tr>
     *   <tr><td>skillIds</td><td><b>不从会话抽</b></td><td>会话不记录「当时启用了哪些技能」；乱猜会让 Agent 带着不属于它的指令</td></tr>
     * </table>
     *
     * <p>刻意保留为空的两项（提示词、技能）由用户在 Agent 编辑页自己填。
     * 「猜一个看起来合理的值」比「留空让人明确知道要填」糟糕得多。
     *
     * <h2>为什么结果一定是草稿</h2>
     *
     * <p>{@code create} 固定写 {@link Agent#STATUS_DRAFT}，而草稿态只有创建者本人能打开
     * （见 {@code AgentAccessService#requireUsable}）。这正好是「自己先用用看」的状态：
     * 想给别人用，得让管理员发布——那是跨用户授权，不能由作者自己决定。
     *
     * @param userId 当前登录用户（必须非空）
     * @param sessionId 源会话 id（必须属于该用户、且是<b>管理模式的普通会话</b>）
     * @param name 新 Agent 名称；为空时用会话标题，标题也为空时用「我的 Agent」
     * @return 新建的 Agent（草稿态）
     * @throws BizException 404 会话不存在或不归你；400 会话是 Agent 会话、不是普通会话
     */
    public AgentVO createFromSession(Long userId, Long sessionId, String name) {
        if (userId == null) {
            throw new BizException(401, "请先登录");
        }
        if (sessionId == null) {
            throw new BizException(400, "缺少会话 id");
        }
        ChatSession session = sessionService.findSession(sessionId);
        // 归属校验：不是自己的会话一律 404（不泄漏存在性），与全项目口径一致
        if (session == null || !userId.equals(session.getUserId())) {
            throw new BizException(404, "会话不存在");
        }
        if (session.getAgentId() != null) {
            // 从一个 Agent 会话再转一个 Agent 会形成套娃，且语义上说不通
            // （那个会话的行为已经被上游 Agent 决定了）
            throw new BizException(400, "该会话属于某个 Agent，不能再转成新的 Agent");
        }
        AgentSaveDTO dto = new AgentSaveDTO();
        dto.setName(resolveAgentName(name, session.getTitle()));
        // 权限取「会话实际生效值」：会话级覆盖优先，否则跟随全局
        dto.setPermission(resolveSessionPermission(session.getPermission()));
        dto.setDefaultModel(resolveSessionModel(session));
        // 先算出「主目录的父目录」：来源会话工作区下的 agent_workspaces。
        // 会话没有工作区时传 null → 落全局约定目录。
        String sessionWs = null;
        try {
            if (session.getWorkspaceId() != null) {
                sessionWs = sessionService.workspacePathOf(session.getWorkspaceId());
            }
        } catch (Exception ignored) {
            /* 取不到工作区就退回全局约定目录 */
        }
        Path agentParent = null;
        if (sessionWs != null && !sessionWs.isBlank()) {
            try {
                agentParent = Path.of(sessionWs.trim())
                        .toAbsolutePath()
                        .normalize()
                        .resolve(AgentWorkspaceService.WORKSPACE_AGENT_SUBDIR);
            } catch (Exception ignored) {
                agentParent = null;
            }
        }
        // 建目录与落库都在 create 里统一完成（只有一处，不会重复建）
        AgentVO created = create(userId, dto, agentParent);
        // 记下来源会话：这是「删会话时连带删 Agent」与「删除前提示」的唯一依据。
        // 没有它，服务端不知道这个 Agent 是从哪个会话转出来的，联动就无从谈起。
        // 单独一次 update 而不是塞进 create：create 是通用的新建入口（后台表单也走它），
        // 不该为了一个转出特有的字段去改它的签名。
        // 只补「来源会话」这一个字段。
        //
        // 主目录路径已经由 create() 统一写好（它按 parentDir 建目录并落库），
        // 这里不要再建一次——那正是上一版的 bug 来源（两个主目录，
        // README 在全局、会话沙箱在工作区，于是 Agent 拿不到知识库里的脚本）。
        try {
            if (created.getId() != null) {
                Agent link = new Agent();
                link.setId(created.getId());
                link.setSourceSessionId(sessionId);
                agentMapper.updateById(link);
                created.setSourceSessionId(sessionId);
            }
        } catch (Exception e) {
            log.warn("记录 Agent {} 的来源会话 {} 失败: {}", created.getId(), sessionId, e.getMessage());
        }
        // 日志只记 id 与长度，不记名称：名称可能来自会话标题，
        // 而标题是「用户第一条消息的摘要」（见 SessionService#onMessage）。
        // 把它写进日志，等于把用户的提问内容落一份到运维可见的地方。
        log.info(
                "用户 {} 把会话 {} 转成 Agent {}（名称 {} 字）",
                userId,
                sessionId,
                created.getId(),
                created.getName() == null ? 0 : created.getName().length());
        return created;
    }

    /**
     * 由「自动补全」流程写回 Agent 配置（目前只有工具白名单）。
     *
     * <p><b>为什么不复用 {@link #update}</b>：那个方法接收 {@code AgentSaveDTO}、
     * 做归属校验、并按 DTO 的「null = 不改」语义逐字段覆盖。这里是系统内部的
     * 一次性写回，调用方已经拿着实体、也刚建出这个 Agent（归属无需再校验）。
     * 硬套 {@code update} 要先把实体转成 DTO，反而多一层出错机会。
     *
     * <p>只更新 allowedTools 一列：避免把调用方手里那份可能过时的实体
     * 整体覆盖回库（比如期间别人改了名称）。
     *
     * <p>失败只记日志：这是补全流程的一部分，不该让「工具没写上」导致转出失败。
     */
    public void updateFromBootstrap(Agent agent) {
        if (agent == null || agent.getId() == null) {
            return;
        }
        try {
            Agent patch = new Agent();
            patch.setId(agent.getId());
            patch.setAllowedTools(agent.getAllowedTools());
            agentMapper.updateById(patch);
        } catch (Exception e) {
            log.warn("写回 Agent {} 的自动补全配置失败: {}", agent.getId(), e.getMessage());
        }
    }

    /** 名称兜底链：入参 → 会话标题 → 「我的 Agent」。 */
    private String resolveAgentName(String name, String sessionTitle) {
        if (name != null && !name.isBlank()) {
            return trimToName(name);
        }
        if (sessionTitle != null && !sessionTitle.isBlank()) {
            return trimToName(sessionTitle);
        }
        return "我的 Agent";
    }

    /** 按 {@link #MAX_NAME_LEN} 截断（会话标题可能是很长的一句提问）。 */
    private String trimToName(String raw) {
        String name = raw.trim().replaceAll("\\s+", " ");
        return name.length() > MAX_NAME_LEN ? name.substring(0, MAX_NAME_LEN) : name;
    }

    /**
     * 会话的有效权限：会话级覆盖优先，否则取全局配置。
     *
     * <p>读不到全局配置时回落「只读」——即便这一项判断失误，
     * 也只是让 Agent 比预期更保守，不会放大能力。
     */
    private String resolveSessionPermission(String sessionPermission) {
        if (Permissions.isValid(sessionPermission)) {
            return sessionPermission;
        }
        try {
            String global = configService.get(null).getPermission();
            return Permissions.isValid(global) ? global : Permissions.READ_ONLY;
        } catch (Exception e) {
            log.warn("读取全局权限失败，转 Agent 时按只读处理: {}", e.getMessage());
            return Permissions.READ_ONLY;
        }
    }

    /**
     * 会话当前生效的模型名。
     *
     * <p>读不到就留空（= 跟随使用者当前提供商）。
     * 留空比塞一个「大概是对的」模型名更安全：模型名写错会导致对话直接报错。
     */
    private String resolveSessionModel(ChatSession session) {
        try {
            ConfigVO config = configService.get(session.getUserId());
            if (config == null) {
                return null;
            }
            // 会话没有模型覆盖时，配置里的当前模型就是这个会话实际在用的
            String model = config.getModel();
            return model == null || model.isBlank() ? null : model.trim();
        } catch (Exception e) {
            log.warn("读取会话 {} 的模型失败，转 Agent 时不固化模型: {}", session.getId(), e.getMessage());
            return null;
        }
    }
}
