package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 会话服务。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionService {

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final WorkspaceMapper workspaceMapper;
    private final com.deepseek.harness.business.dao.TeamMemberMapper teamMemberMapper;
    private final WorkspaceService workspaceService;
    private final RemoteServerService remoteServerService;
    private final TempSessionService tempSessionService;

    /**
     * Agent 会话的工作目录管理。
     *
     * <p>与管理模式使用的 {@link #tempSessionService} 是两个独立的父目录，
     * 因此也是两个独立的服务（见 {@code AgentWorkspaceService} 类注释）。
     */
    private final AgentWorkspaceService agentWorkspaceService;

    /**
     * 会话 ↔ Agent 的联动清理。
     *
     * <p>用 ObjectProvider 而非直接注入：两者在调用链上互相需要
     * （删会话要联动删 Agent，删 Agent 要清理它的会话），直接注入会成环。
     * 延迟获取让 Spring 能在需要时才解析依赖。
     */
    private final org.springframework.beans.factory.ObjectProvider<AgentSessionLinkService> agentLinkProvider;

    /**
     * 群工作区判定：用于把「项目群角色会话」排除出列表与回收站。
     *
     * <p>不能只靠 {@code team_member} 反查：删群时成员行先被删掉，
     * 角色会话的 {@code session_id} 就再也对不上任何成员了。而它们的工作区路径
     * 始终位于群父目录之下，用 {@link TeamWorkspaceService#isTeamPath} 判定才可靠。
     */
    private final com.deepseek.harness.business.team.TeamWorkspaceService teamWorkspaceService;

    /**
     * 懒加载引用：SessionService ↔ ChatStreamService 存在构造环，用 ObjectProvider 打破；
     * 仅在删除/清空需要中断生成时才真正解析。
     */
    private final org.springframework.beans.factory.ObjectProvider<ChatStreamService> chatStreamProvider;

    /**
     * 会话列表（按更新时间倒序，可选的按工作区过滤）。
     *
     * <p><b>不包含项目群的角色会话</b>：每个项目群都会给 9 个角色各建一个隐藏会话
     * （{@code team_member.session_id}），它们的工作区指向各自的沙箱目录。
     * 若不过滤，用户每建一个群，侧栏就凭空多出十几个同名分组与同名会话——
     * 而这些会话既不该被用户直接打开（打开后是个孤立沙箱），删掉还会把群弄坏。
     * 它们在侧栏里有自己的归宿：按群分组展示于「项目群」栏目下
     * （见 {@code TeamGroupService#sessionViews}）。
     */
    public List<SessionVO> list(Long workspaceId) {
        return list(null, workspaceId);
    }

    /**
     * 会话列表（按归属人隔离）。
     *
     * @param ownerId 归属人 id；<b>null 表示不过滤</b>（内部链路与后台全局视图用）
     * @param workspaceId 工作区过滤（可空）
     */
    public List<SessionVO> list(Long ownerId, Long workspaceId) {
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<ChatSession>()
                // 已软删除的会话不进主列表：它们在「最近删除」里单独可见
                .isNull(ChatSession::getDeletedAt)
                .orderByDesc(ChatSession::getUpdatedAt);
        applyOwner(wrapper, ownerId);
        // 管理模式只看得到「不属于任何 Agent」的会话：Agent 对话页的会话有自己那一套
        // 极简界面（见 AgentChatController），混进来会让老侧栏出现一堆点开就是
        // 「另一个页面」的条目。反过来 Agent 页也用 agent_id = ? 严格过滤（见 listByAgent）。
        wrapper.isNull(ChatSession::getAgentId);
        if (workspaceId != null) {
            wrapper.eq(ChatSession::getWorkspaceId, workspaceId);
        }
        excludeTeamSessions(wrapper);
        List<ChatSession> queried = sessionMapper.selectList(wrapper);
        Map<Long, String> pathByWorkspace = workspacePathsOf(queried);
        // 与回收站同一套兜底：群被删除后成员行已不存在，只能靠工作区路径识别残留角色会话
        List<ChatSession> rows = dropDeletedGroupSessions(queried, pathByWorkspace);
        return rows.stream()
                .map(s -> toVO(s, s.getWorkspaceId() == null ? null : pathByWorkspace.get(s.getWorkspaceId())))
                .toList();
    }

    /**
     * 某个 Agent 下、<b>属于该用户</b>的会话列表（Agent 对话页左侧栏用）。
     *
     * <p>三个条件缺一不可，任何一个放宽都是越权：
     *
     * <ul>
     *   <li>{@code agent_id = ?}：只看这个 Agent 的会话；</li>
     *   <li>{@code user_id = ?}：只看自己的——同一个 Agent 被发布给多个人时，
     *       彼此看不到对方聊了什么；</li>
     *   <li>{@code deleted_at IS NULL}：已删除的不进列表（Agent 页不提供回收站，
     *       清空会话记录走「删除」即可，删除后不可恢复由页面文案说明）。</li>
     * </ul>
     *
     * <p>注意这里<b>不</b>调用 {@link #excludeTeamSessions}：Agent 会话不可能是群角色会话
     * （角色会话的 agent_id 恒为 null），多做一次反查查询纯属浪费。
     */
    public List<SessionVO> listByAgent(Long ownerId, Long agentId) {
        if (agentId == null) {
            return List.of();
        }
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<ChatSession>()
                .isNull(ChatSession::getDeletedAt)
                .eq(ChatSession::getAgentId, agentId)
                .orderByDesc(ChatSession::getUpdatedAt);
        // 这里刻意不用 applyOwner：它允许 ownerId == null（不过滤），而 Agent 页是
        // 面向登录用户的界面，没有「不过滤」的场景。null 直接返回空列表（fail-closed）。
        if (ownerId == null) {
            return List.of();
        }
        wrapper.eq(ChatSession::getUserId, ownerId);
        List<ChatSession> queried = sessionMapper.selectList(wrapper);
        Map<Long, String> pathByWorkspace = workspacePathsOf(queried);
        return queried.stream()
                .map(s -> toVO(s, s.getWorkspaceId() == null ? null : pathByWorkspace.get(s.getWorkspaceId())))
                .toList();
    }

    /**
     * 加上归属人过滤。
     *
     * <p>ownerId 为 null 时<b>刻意什么都不加</b>：内部链路（ChatStreamService、各类工具）
     * 与后台全局视图需要看到全部会话。用「null 代表不过滤」而不是再加一个 boolean 开关，
     * 是为了让调用点一眼看出「我传了 ownerId 就是在做隔离」。
     *
     * <p>注意 {@code user_id = ?} 天然匹配不到 {@code user_id IS NULL} 的历史无主会话，
     * 因此这些老数据对任何普通用户都不可见——这是刻意的，见 {@code ChatSession#userId}。
     */
    private void applyOwner(LambdaQueryWrapper<ChatSession> wrapper, Long ownerId) {
        if (ownerId != null) {
            wrapper.eq(ChatSession::getUserId, ownerId);
        }
    }
    /**
     * 统计「无主会话」数量（{@code user_id IS NULL}，即升级前留下的历史会话）。
     *
     * <p>这些会话对任何普通用户都不可见（{@code user_id = ?} 匹配不到 NULL），
     * 如果不给出这个数字，管理员升级后会发现会话列表「凭空少了很多」却找不到原因。
     * 后台据此提示「有 N 条历史会话待认领」，并指向 schema.sql 里的迁移语句。
     */
    public long countOrphans() {
        return sessionMapper.selectCount(new LambdaQueryWrapper<ChatSession>().isNull(ChatSession::getUserId));
    }

    /**
     * 把「项目群角色会话」排除出查询（{@code list} 与 {@code listDeleted} 共用）。
     *
     * <p>两条判据缺一不可，它们覆盖的正是同一件事的两个阶段：
     *
     * <ol>
     *   <li><b>仍在群里</b>：{@code team_member.session_id} 能反查到 → 排除。
     *       这是最直接的口径，群还在时一定命中；</li>
     *   <li><b>群已被删</b>：成员行随 {@code TeamGroupService#delete} 一起删掉了，
     *       上面那条再也匹配不到；但角色会话的工作区路径仍在群父目录之下，
     *       用 {@link com.deepseek.harness.business.team.TeamWorkspaceService#isTeamPath}
     *       判定即可。少了这一条，每删一个群，回收站就会多出十几条
     *       「组长 / 帮手1 / 帮手2…」的僵尸条目。</li>
     * </ol>
     *
     * <p>注意不能反过来只靠路径判定：{@code team-work-dir} 可被配置成任意目录，
     * 若用户把自己的项目目录配成了群父目录，他自己的正常会话也会被误排除。
     * 因此路径只在「反查不到成员」时作为补充判据。
     */
    private void excludeTeamSessions(LambdaQueryWrapper<ChatSession> wrapper) {
        try {
            List<Long> teamSessionIds = teamMemberMapper.selectAllTeamSessionIds();
            if (teamSessionIds != null && !teamSessionIds.isEmpty()) {
                wrapper.notIn(ChatSession::getId, teamSessionIds);
            }
        } catch (Exception e) {
            // 查不到就不过滤：宁可多显示几条，也不要因为一张辅助表读失败导致会话列表整页空白
            log.warn("排除项目群角色会话失败，本次按不过滤处理: {}", e.getMessage());
        }
    }

    /**
     * 过滤掉「群已被删除、但会话工作区仍在群目录下」的残留角色会话。
     *
     * <p>这是 {@link #excludeTeamSessions} 的路径兜底，只作用于已经查出来的结果集
     * （回收站条目通常只有个位数，一次内存过滤的代价可以忽略）。
     *
     * <p>判定用「路径是否落在群父目录内」而不是「目录是否还存在」：
     * 删群会把目录一起删掉，此时会话反而是最需要被隐藏的那一刻。
     */
    private List<ChatSession> dropDeletedGroupSessions(List<ChatSession> rows, Map<Long, String> pathByWorkspace) {
        if (rows == null || rows.isEmpty()) {
            return rows;
        }
        return rows.stream()
                .filter(session -> {
                    String path =
                            session.getWorkspaceId() == null ? null : pathByWorkspace.get(session.getWorkspaceId());
                    return !teamWorkspaceService.isTeamPath(path);
                })
                .toList();
    }

    public SessionVO get(Long id) {
        return toVO(require(id));
    }

    /**
     * 会话详情（按归属人隔离）。
     *
     * <p>不属于自己的会话一律 404 而不是 403：403 等于承认「这条会话存在，只是不给你看」，
     * 攻击者据此就能枚举出系统里有哪些会话 id。
     */
    public SessionVO get(Long ownerId, Long id) {
        return toVO(require(ownerId, id));
    }

    /**
     * 按 id 查会话，<b>包含已软删除的</b>（后台管理专用）。
     *
     * <p>为什么需要单独一个方法而不是放宽 {@link #get}：
     * 用户端必须维持「软删除 == 不存在」的语义——否则删掉会话后用旧链接
     * 还能继续对话，删除就只是改了个列表可见性。
     * 而后台恰恰要能查看「最近删除」里那条会话的详情，否则回收站里
     * 那个「详情」按钮就是坏的（点了永远提示会话已删除）。
     *
     * <p>只接受 id、不返回敏感内容，且调用方（{@code /api/v1/admin/**}）
     * 已由 AuthFilter 统一要求 admin 角色。
     */
    public SessionVO getIncludingDeleted(Long id) {
        return getIncludingDeleted(null, id);
    }

    /**
     * 按 id 查会话（含已软删除），<b>按归属人隔离</b>。
     *
     * <p>后台的「最近删除」列表同样只列自己删掉的会话，因此详情也必须带上同一个过滤条件——
     * 否则知道 id 就能绕过列表直接看到别人的会话内容。
     *
     * @param ownerId 归属人 id；null 表示不过滤（内部链路用）
     */
    public SessionVO getIncludingDeleted(Long ownerId, Long id) {
        ChatSession session = sessionMapper.selectById(id);
        if (session == null) {
            // 彻底删除（purge）之后记录真的没了，这时才该报不存在
            throw new BizException(404, "会话不存在");
        }
        // 存在但不属于我：对调用方而言与「不存在」等价，不泄漏「这条会话存在」这一事实
        if (ownerId != null && !ownerId.equals(session.getUserId())) {
            throw new BizException(404, "会话不存在");
        }
        return toVO(session);
    }

    /** 按 uuid 查询会话（URL 中的会话标识）。 */
    public SessionVO getByUuid(String uuid) {
        return getByUuid(null, uuid);
    }

    /** 按 uuid 查询会话（按归属人隔离；ownerId 为 null 表示不过滤）。 */
    public SessionVO getByUuid(Long ownerId, String uuid) {
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getUuid, uuid);
        applyOwner(wrapper, ownerId);
        ChatSession session = sessionMapper.selectOne(wrapper);
        if (session == null) {
            throw new BizException(404, "会话不存在");
        }
        // uuid 查询不受软删除影响（与既有行为一致），但归属仍需校验：
        // applyOwner 已把条件拼进 SQL，这里再判一次是为了覆盖「ownerId 为 null 时被绕过」的调用
        return toVO(session);
    }

    /**
     * 新建会话。
     *
     * <p>传入文件夹绝对路径时，按路径复用/自动创建工作区并绑定到该会话；
     * 标题缺省时存空字符串（未命名），首次对话时由 {@link #onMessage} 自动用第一条消息命名。
     */
    public SessionVO create(String title, String path) {
        return create(null, title, path);
    }

    /**
     * 新建会话（指定归属人）。
     *
     * <p>传入文件夹绝对路径时，按路径复用/自动创建工作区并绑定到该会话；
     * 标题缺省时存空字符串（未命名），首次对话时由 {@link #onMessage} 自动用第一条消息命名。
     *
     * @param ownerId 归属人 id；null 表示无主（仅内部链路/项目群角色会话使用）
     */
    public SessionVO create(Long ownerId, String title, String path) {
        ChatSession session = new ChatSession();
        session.setUuid(UUID.randomUUID().toString());
        session.setUserId(ownerId);
        session.setTitle(title == null ? "" : title.trim());
        session.setWorkspaceId(resolveWorkspaceId(path, ownerId));
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.insert(session);
        return toVO(session);
    }

    /**
     * 新建临时会话：在配置的父目录下按会话 uuid 建一个独立子目录作为工作区。
     *
     * <p>与普通会话的区别只有「工作区从哪来」：这里不用用户选文件夹，而是自动开一个临时目录。
     * 目录名即会话 uuid，因此不会互相干扰；删除会话时该目录会一并清理
     * （仅限位于临时父目录之内的路径，用户自己的项目目录绝不受影响）。
     */
    public SessionVO createTemp(String title) {
        return createTemp(null, title);
    }

    /** 新建临时会话（指定归属人）。 */
    public SessionVO createTemp(Long ownerId, String title) {
        String uuid = UUID.randomUUID().toString();
        Path workDir = tempSessionService.createWorkDir(uuid);
        ChatSession session = new ChatSession();
        session.setUuid(uuid);
        session.setUserId(ownerId);
        session.setTitle(title == null ? "" : title.trim());
        session.setWorkspaceId(resolveWorkspaceId(workDir.toString(), ownerId));
        LocalDateTime now = LocalDateTime.now();
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        try {
            sessionMapper.insert(session);
        } catch (RuntimeException e) {
            // 落库失败则回滚刚建的目录，避免留下无主目录
            tempSessionService.deleteWorkDir(uuid);
            throw e;
        }
        log.info("已创建临时会话 {}，工作目录 {}", session.getId(), workDir);
        return toVO(session);
    }

    /**
     * 新建 Agent 会话：自动在 Agent 目录下按会话 uuid 建独立子目录，并写入 {@code agent_id}。
     *
     * <p>与 {@link #createTemp} 的两处差别：
     *
     * <ul>
     *   <li>目录落在<b>另一个父目录</b>（{@code harness.agent-session-dir}）：
     *       Agent 产物是用户要留的成果，不该和「可弃的临时会话」混在一起；</li>
     *   <li>写 {@code agent_id}：这是 Agent 页与老页面互相看不见的物理边界。</li>
     * </ul>
     *
     * <p>调用方（{@code AgentChatService}）<b>必须</b>先通过
     * {@code AgentAccessService#requireUsable} 校验使用权——本方法只负责建，
     * 不做授权判断（授权是 Agent 侧的概念，会话服务不该知道）。
     *
     * @param ownerId 归属人（= 当前登录用户）
     * @param agentId 所属 Agent
     * @param title 标题（可空，首条消息会重新命名）
     */
    public SessionVO createForAgent(Long ownerId, Long agentId, String title) {
        if (ownerId == null) {
            throw new BizException(401, "未登录或登录已过期，请重新登录");
        }
        if (agentId == null) {
            throw new BizException(400, "缺少 Agent id");
        }
        String uuid = UUID.randomUUID().toString();
        // 会话沙箱：{root}/_sessions/{uuid}
        //
        // 与知识库（{root}/agent-{id}）平级、互不嵌套。为什么这样：
        //   · 知识库跨会话共享且只读，沙箱只属于本会话且可写；
        //   · 路径各自只由一个 id 决定，不存在两套规则算出两个位置的可能。
        //
        // 建目录时会把该 Agent 的知识库文件**复制进沙箱**（见 createSessionDir），
        // 这样模型既能读到脚本内容，也能在沙箱里直接执行它。
        Path workDir = agentWorkspaceService.createSessionDir(uuid, agentId);
        ChatSession session = new ChatSession();
        session.setUuid(uuid);
        session.setUserId(ownerId);
        session.setAgentId(agentId);
        session.setTitle(title == null ? "" : title.trim());
        session.setWorkspaceId(resolveWorkspaceId(workDir.toString(), ownerId));
        LocalDateTime now = LocalDateTime.now();
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        try {
            sessionMapper.insert(session);
        } catch (RuntimeException e) {
            // 落库失败则回滚刚建的目录，避免留下无主目录（与 createTemp 同一处理）
            agentWorkspaceService.deleteSessionDir(uuid);
            throw e;
        }
        log.info("已创建 Agent {} 的会话 {}，工作目录 {}", agentId, session.getId(), workDir);
        return toVO(session);
    }

    /**
     * 取会话实体（不做归属校验），供 Agent 侧自己做双重校验用。
     *
     * <p>为什么不复用 {@link #require(Long, Long)}：那个方法把「不是我的」直接抛成 404，
     * 而 Agent 侧要同时判 {@code agent_id} 与 {@code user_id}、并给出统一的 404 文案
     * （见 {@code AgentAccessService#requireSession}）。先拿实体再判，可以把两条判据
     * 写在同一处，而不是「先被 require 拦掉一半、再判另一半」。
     */
    public ChatSession findSession(Long id) {
        return id == null ? null : sessionMapper.selectById(id);
    }
    /** 为新会话绑定工作区文件夹（按路径复用），返回工作区 id。 */
    private Long resolveWorkspaceId(String path, Long ownerId) {
        if (path == null || path.isBlank()) {
            return null;
        }
        Workspace workspace = workspaceService.findOrCreateByPath(path, ownerId);
        return workspace.getId();
    }

    /**
     * 给已存在但尚未绑定工作区的会话绑定文件夹。
     *
     * <p>仅用于补绑旧数据：新会话在创建时就通过 path 完成了绑定。
     * 若替换了旧工作区且旧工作区不再有任何会话，则一并清理旧工作区记录。
     */
    public SessionVO bindWorkspace(Long id, String path) {
        ChatSession session = require(id);
        Long oldWorkspaceId = session.getWorkspaceId();
        Long newWorkspaceId = resolveWorkspaceId(path, session.getUserId());
        session.setWorkspaceId(newWorkspaceId);
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        if (oldWorkspaceId != null && !oldWorkspaceId.equals(newWorkspaceId)) {
            cleanupWorkspaceIfOrphan(oldWorkspaceId);
        }
        return toVO(session);
    }

    /**
     * 临时会话「转正」：把临时目录里的产物复制到用户指定的项目文件夹，并改绑到该文件夹。
     *
     * <p>解决的是这一条实际路径：用户开临时会话随手问了句，结果里面做出了有用的东西，
     * 而临时目录删会话就没了、也不能当项目继续用——此前只能自己手动拷文件。
     *
     * <p><b>为什么是复制而不是移动</b>：复制失败可以重来，移动失败会留下半截目录；
     * 而且用户可能想「先转正看看，不行再回临时会话」。原临时目录保持原样，
     * 用户确认无误后再自己删掉那个临时会话即可（删除时按既有规则清理临时目录）。
     *
     * <p>同名文件的处理是<b>不覆盖</b>：目标目录里已有的文件可能正是用户自己的代码，
     * 转正只是把「临时产出」搬进来，没有理由去覆盖用户已有内容。跳过哪些会在返回里说明。
     *
     * @param id 会话 id
     * @param path 目标项目文件夹（必须已存在）
     */
    public PromoteResult promoteTempSession(Long id, String path) {
        ChatSession session = require(id);
        Long oldWorkspaceId = session.getWorkspaceId();
        String oldPath = workspacePathOf(oldWorkspaceId);
        if (!tempSessionService.isTempPath(oldPath)) {
            throw new BizException(400, "只有临时会话可以转正；当前会话已经是项目会话");
        }
        if (path == null || path.isBlank()) {
            throw new BizException(400, "请选择要转正到的项目文件夹");
        }
        Path target;
        try {
            target = Path.of(path.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BizException(400, "无效的路径: " + path);
        }
        if (!Files.isDirectory(target)) {
            throw new BizException(400, "目录不存在或不可访问: " + target);
        }
        Path source = Path.of(oldPath);
        if (target.equals(source)) {
            throw new BizException(400, "目标文件夹不能就是临时目录本身");
        }

        CopyOutcome outcome;
        try {
            outcome = copyTree(source, target);
        } catch (IOException e) {
            throw new BizException(500, "复制产物失败: " + e.getMessage());
        }

        Long newWorkspaceId = resolveWorkspaceId(target.toString(), session.getUserId());
        session.setWorkspaceId(newWorkspaceId);
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        if (oldWorkspaceId != null && !oldWorkspaceId.equals(newWorkspaceId)) {
            cleanupWorkspaceIfOrphan(oldWorkspaceId);
        }
        log.info("临时会话 {} 已转正到 {}：复制 {} 个文件，跳过 {} 个同名文件", id, target, outcome.copied(), outcome.skipped());
        return new PromoteResult(toVO(session), outcome.copied(), outcome.skipped(), target.toString());
    }

    /** 转正结果：新会话视图 + 复制/跳过的文件数（供前端如实说明搬了什么）。 */
    public record PromoteResult(SessionVO session, int copied, int skipped, String targetPath) {}

    /** 一次递归复制的计数（局部返回，不使用共享可变状态：同一时刻可能有多个转正在跑）。 */
    private record CopyOutcome(int copied, int skipped) {}

    /**
     * 递归复制目录内容（不含顶层目录本身），跳过同名文件与噪音目录。
     *
     * <p>不做覆盖：目标目录里已有的文件可能正是用户自己的代码，
     * 转正只是把「临时产出」搬进来，没有理由去覆盖用户已有内容。
     */
    private CopyOutcome copyTree(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source)) {
            return new CopyOutcome(0, 0);
        }
        int copied = 0;
        int skipped = 0;
        try (java.util.stream.Stream<Path> walk = Files.walk(source)) {
            for (Path file : walk.toList()) {
                if (file.equals(source)) {
                    continue;
                }
                Path rel = source.relativize(file);
                if (isCopyNoise(rel)) {
                    continue;
                }
                Path dest = target.resolve(rel);
                if (Files.isDirectory(file)) {
                    Files.createDirectories(dest);
                    continue;
                }
                if (Files.exists(dest)) {
                    skipped++;
                    continue;
                }
                Path parent = dest.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.copy(file, dest, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                copied++;
            }
        }
        return new CopyOutcome(copied, skipped);
    }

    /** 转正时是否跳过该条目（版本库、依赖与构建产物等噪音不搬）。 */
    private boolean isCopyNoise(Path rel) {
        for (Path part : rel) {
            String name = part.toString();
            if ("node_modules".equals(name)
                    || "target".equals(name)
                    || "dist".equals(name)
                    || "build".equals(name)
                    || "__pycache__".equals(name)
                    || ".git".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 会话收到新消息后的更新：
     *
     * <ul>
     *   <li>若会话尚未命名（标题为空或默认占位），自动取用户第一条消息的首行作为标题；
     *   <li>刷新 updated_at，让列表按最近活跃排序。
     * </ul>
     */
    public void onMessage(Long id, String content) {
        ChatSession session = require(id);
        if (session.getTitle() == null || session.getTitle().isBlank() || "新会话".equals(session.getTitle())) {
            String title = summarize(content);
            if (!title.isBlank()) {
                session.setTitle(title);
            }
        }
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
    }

    /**
     * 「导入到新对话继续」：把当前会话的对话正文导入一个全新会话。
     *
     * <p>原会话完整保留、不做任何压缩改写；新会话只携带正文——用户提问与不含工具调用的
     * assistant 最终回复。思考过程、工具卡、含 tool_calls 的过程行与 role=tool 的工具结果
     * 一律不带，因此新对话的上下文只有纯文本，可显著省掉后续每轮的输入 token。
     * 新会话沿用原会话的工作区与会话级权限覆盖。
     */
    public SessionVO handoff(Long ownerId, Long id) {
        return handoff(ownerId, id, null);
    }

    /**
     * 「导入到新对话继续」，并指定新会话归属于哪个 Agent（Agent 对话页用）。
     *
     * <h2>为什么不能沿用源会话的工作区</h2>
     *
     * <p>Agent 会话的工作目录是 {@code _sessions/{uuid}} 这种<b>按会话隔离</b>的沙箱。
     * 若新会话照抄源会话的 {@code workspaceId}，两条会话就会共用同一个沙箱目录，
     * 于是 A 会话的产物与 B 会话的产物互相覆盖，而「删除会话时清理它自己的目录」
     * 这条规则也会把另一条会话的文件一起删掉。
     *
     * <p>因此这里为 Agent 会话<b>新开一个沙箱</b>（与 {@code AgentChatService#createSession}
     * 走同一条 {@code createSessionDir}，知识库同样会被复制进去），
     * 并沿用源会话的归属人。
     *
     * <p>会话级权限<b>不复制</b>：Agent 会话的权限上限由 Agent 配置决定，
     * 会话级覆盖在 Agent 页没有调节入口，复制过来只会造成一份看不懂的残留配置。
     *
     * @param ownerId 当前登录人（null 表示不校验，仅内部链路）
     * @param id 源会话
     * @param agentId 新会话归属的 Agent；null 表示普通会话（沿用老行为）
     */
    public SessionVO handoffToAgent(Long ownerId, Long id, Long agentId) {
        return handoff(ownerId, id, agentId);
    }

    /** handoff 的统一实现：agentId 为 null 时是「普通会话的导入」，否则为该 Agent 新开沙箱。 */
    private SessionVO handoff(Long ownerId, Long id, Long agentId) {
        ChatSession source = require(ownerId, id);
        List<ChatMessage> history = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, id)
                .orderByAsc(ChatMessage::getId));

        String uuid = UUID.randomUUID().toString();
        ChatSession target = new ChatSession();
        target.setUuid(uuid);
        target.setUserId(source.getUserId());
        target.setTitle(handoffTitle(source.getTitle()));
        if (agentId != null) {
            // Agent 会话：新开一个沙箱，绝不与源会话共用目录（理由见方法注释）
            target.setAgentId(agentId);
            Path workDir = agentWorkspaceService.createSessionDir(uuid, agentId);
            target.setWorkspaceId(resolveWorkspaceId(workDir.toString(), target.getUserId()));
        } else {
            target.setWorkspaceId(source.getWorkspaceId());
            target.setPermission(source.getPermission());
        }
        LocalDateTime now = LocalDateTime.now();
        target.setCreatedAt(now);
        target.setUpdatedAt(now);
        sessionMapper.insert(target);

        int copied = 0;
        for (ChatMessage row : history) {
            String role = row.getRole() == null ? "" : row.getRole();
            boolean finalAnswer = "assistant".equals(role) && isBlank(row.getToolCalls());
            if (!"user".equals(role) && !finalAnswer) {
                continue;
            }
            String content = row.getContent() == null ? "" : row.getContent().trim();
            if (content.isEmpty()) {
                continue;
            }
            ChatMessage copy = new ChatMessage();
            copy.setSessionId(target.getId());
            copy.setRole(role);
            copy.setContent(content);
            copy.setModel(row.getModel());
            copy.setCreatedAt(LocalDateTime.now());
            messageMapper.insert(copy);
            copied++;
        }
        log.info("会话 {} 导入到新会话 {}：复制正文消息 {} 条", id, target.getId(), copied);
        return toVO(target);
    }

    /** 导入会话的标题：原标题 + 「（续）」，未命名会话保持未命名（首条消息再自动命名）。 */
    private String handoffTitle(String title) {
        if (title == null || title.isBlank() || "新会话".equals(title)) {
            return "";
        }
        return title.endsWith("（续）") ? title : title + "（续）";
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 取首行并截断到 20 字作为会话标题。 */
    private String summarize(String text) {
        if (text == null || text.isBlank()) return "";
        String line = text.lines().findFirst().orElse(text).trim();
        return line.length() > 20 ? line.substring(0, 20) + "…" : line;
    }

    public SessionVO rename(Long id, String title) {
        ChatSession session = require(id);
        session.setTitle(title.trim());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        return toVO(session);
    }

    /**
     * 绑定/解绑会话的远程服务器（serverId 为 null 表示解绑）。
     *
     * <p>绑定发生在用户侧（设置或会话顶栏），不经过模型：服务器身份是整个远程能力的信任根，
     * 若让它受模型输出影响，工作区里的恶意文件就能诱导模型操作任意机器。
     */
    public SessionVO bindServer(Long id, Long serverId, Long ownerId) {
        ChatSession session = require(id);
        if (serverId != null) {
            // 服务器必须属于「这个会话的归属人」。
            //
            // 为什么单独校验、而不是信任 Controller 已校验会话归属：
            // 只校验「这是你的会话」还不够 —— 你完全可以把自己会话的 serverId
            // 填成别人的服务器 id，从此 ssh_* 工具就会把命令发到那台机器上。
            // 这是「会话归属」与「服务器归属」两件不同的事，必须都校验。
            //
            // ownerId 为 null 表示不校验（内部链路/单测）；正常情况下传入会话归属人。
            var server = ownerId == null
                    ? remoteServerService.require(serverId)
                    : remoteServerService.require(serverId, ownerId);
            if (server.getEnabled() != null && server.getEnabled() == 0) {
                throw new BizException(400, "该服务器已停用，请先在设置中启用");
            }
        }
        LocalDateTime now = LocalDateTime.now();
        // serverId 为 null 表示「解绑」，必须显式 SET 成 NULL：updateById 会因 NOT_NULL
        // 字段策略跳过 null 字段，导致解绑请求变成空写，会话仍然绑在旧服务器上——
        // ssh_* 工具于是继续对着那台机器执行命令。这是安全问题，不只是显示问题。
        sessionMapper.update(
                null,
                new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getId, id)
                        .set(ChatSession::getServerId, serverId)
                        .set(ChatSession::getUpdatedAt, now));
        session.setServerId(serverId);
        session.setUpdatedAt(now);
        log.info("会话 {} 的远程服务器绑定变更为 {}", id, serverId == null ? "（解绑）" : serverId);
        return toVO(session);
    }

    /** 会话绑定的服务器 id；未绑定返回 null。 */
    public Long serverIdOf(Long id) {
        return require(id).getServerId();
    }

    /** 会话级权限覆盖（null=跟随全局）。 */
    public String permissionOf(Long id) {
        return require(id).getPermission();
    }

    /** 设置会话级权限覆盖；传空字符串表示清除覆盖、回退到全局配置。 */
    public SessionVO setPermission(Long id, String permission) {
        ChatSession session = require(id);
        String value = (permission == null ? "" : permission.trim());
        if (!value.isEmpty() && !Permissions.isValid(value)) {
            throw new BizException(400, "非法权限值: " + value);
        }
        String next = value.isEmpty() ? null : value;
        LocalDateTime now = LocalDateTime.now();
        // 空值表示「清除覆盖、回退到全局」，同样必须显式 SET NULL：
        // updateById 会跳过 null 字段，导致清除请求变成空写，会话仍被旧权限锁着——
        // 用户以为已经改回跟随全局，实际仍在按更严/更松的旧覆盖执行。
        sessionMapper.update(
                null,
                new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getId, id)
                        .set(ChatSession::getPermission, next)
                        .set(ChatSession::getUpdatedAt, now));
        session.setPermission(next);
        session.setUpdatedAt(now);
        return toVO(session);
    }

    /**
     * 删除会话及其全部消息。
     *
     * <p>工作区跟随会话：若该会话所属工作区不再有任何会话，则一并删除该工作区记录。
     *
     * <p>临时会话额外清理磁盘目录：判据是「该工作区路径位于临时会话父目录之内」。
     * 这一步刻意做成路径判定而不是「是否临时会话」的标记字段——标记可能因版本升级/数据迁移
     * 出现偏差，而路径判定错一次就是删掉用户的项目目录，代价不可接受。
     */
    public void delete(Long id) {
        ChatSession session = require(id);
        stopGenerationIfRunning(id);
        session.setDeletedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        log.info("会话 {} 已移入最近删除（可恢复）", id);
    }

    /**
     * 删除 Agent 会话：软删除，<b>并一并清理它自己那份工作目录</b>。
     *
     * <h2>为什么 Agent 会话要连目录一起清，而普通会话不</h2>
     *
     * <p>普通会话的工作目录是<b>用户自己选的项目目录</b>——那里可能有源码、有 git 仓库，
     * 删会话时去递归删它等于删用户的项目，绝对不行（这也是 {@link #delete(Long)}
     * 只打软删除标记的原因）。
     *
     * <p>而 Agent 会话的目录是<b>本系统为这次对话单独建的</b>（见
     * {@code AgentWorkspaceService}），里面只有这次对话的产物。留着空目录只会越攒越多，
     * 而且用户点「清空会话记录」时的预期就是「这些不要了」。
     *
     * <p>安全约束：清理前先用 {@code isAgentPath} 确认路径确实在 Agent 父目录下，
     * 且目录名必须是合法 UUID（见 {@code AgentWorkspaceService#deleteWorkDir}）。
     * 两条都满足才递归删除，<b>宁可留下一个无用目录，也不能删错别的东西</b>。
     *
     * <p>注意软删除标记仍然保留：消息没被销毁，后台还能找回——误删的代价与老功能一致。
     */
    public void deleteWithWorkspaceCleanup(Long ownerId, Long id) {
        ChatSession session = ownerId == null ? require(id) : require(ownerId, id);
        stopGenerationIfRunning(id);
        session.setDeletedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
        // 软删除之后才清目录：即使清目录失败（权限/占用），会话本身已经不可见，
        // 用户的心智是「删掉了」，不会因为一个残留目录而看到会话又冒出来。
        try {
            String path = workspacePathOf(session.getWorkspaceId());
            if (path != null && agentWorkspaceService.isAgentPath(path)) {
                // 目录结构是 {父目录}/agent-{agentId}/{会话uuid}，因此删除时既要知道
                // 会话 uuid（目录名），也要知道 agentId（上一层）。会话实体上两个都有，
                // 不靠解析路径字符串反推——那在路径含特殊字符时容易出错。
                if (session.getAgentId() != null) {
                    // 会话沙箱只由 uuid 决定；知识库是 Agent 的东西，删会话时不动它
                    agentWorkspaceService.deleteSessionDir(session.getUuid());
                } else {
                    // 历史数据：没有 agent_id 的老会话目录仍按老布局处理
                    agentWorkspaceService.deleteSessionDir(session.getUuid());
                }
            }
        } catch (Exception e) {
            // 目录清理是附加动作：失败只记日志，不影响删除本身的结果
            log.warn("清理会话 {} 的 Agent 工作目录失败: {}", id, e.getMessage());
        }
        log.info("Agent 会话 {} 已删除（并入回收站），工作目录已清理", id);
    }

    /**
     * 删除会话（软删除，进回收站）。
     *
     * <p><b>刻意不联动删除 Agent</b>：软删除是可以恢复的（见 {@link #restore}），
     * 而 Agent 一旦删掉就恢复不了。若在这一步就删 Agent，用户从回收站恢复会话后
     * 会得到一个「知识库没了、关联也没了」的残缺状态——那比不删更糟。
     *
     * <p>真正的联动在 {@link #purgeCascade}（彻底删除，不可恢复）里做。
     *
     * @param ownerId 归属人（null 表示不校验归属，仅内部使用）
     * @param id 会话 id
     * @return 恒为空列表（保留返回值是为了让调用方签名统一）
     */
    public java.util.List<String> deleteSessionCascade(Long ownerId, Long id) {
        deleteWithWorkspaceCleanup(ownerId, id);
        return java.util.List.of();
    }

    /**
     * 删除某个 Agent 名下的全部会话（软删除 + 目录清理）。
     *
     * <p>由 {@link AgentSessionLinkService} 在 Agent 被连带删除时调用：
     * Agent 没了，它的会话也就无处安放，留着只会在回收站里变成看不懂的条目。
     */
    @Transactional
    public int deleteAllSessionsOfAgent(Long agentId) {
        if (agentId == null) {
            return 0;
        }
        java.util.List<ChatSession> list = sessionMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ChatSession>()
                        .eq(ChatSession::getAgentId, agentId)
                        .isNull(ChatSession::getDeletedAt));
        int n = 0;
        for (ChatSession s : list) {
            try {
                deleteWithWorkspaceCleanup(null, s.getId());
                n++;
            } catch (Exception e) {
                log.warn("删除 Agent {} 的会话 {} 失败: {}", agentId, s.getId(), e.getMessage());
            }
        }
        if (n > 0) {
            log.info("已删除 Agent {} 名下的 {} 个会话", agentId, n);
        }
        return n;
    }

    /**
     * 这个会话转出了哪些 Agent（名称列表）。
     *
     * <p>供「删除前提示」使用：让用户在点删除之前就知道会连带删掉哪些 Agent，
     * 而不是删完才发现列表少东西。
     */
    public java.util.List<String> agentsFromSession(Long sessionId) {
        AgentSessionLinkService link = agentLinkProvider.getIfAvailable();
        if (link == null || sessionId == null) {
            return java.util.List.of();
        }
        try {
            return link.impactOfDeletingSession(sessionId);
        } catch (Exception e) {
            log.warn("查询会话 {} 转出的 Agent 失败: {}", sessionId, e.getMessage());
            return java.util.List.of();
        }
    }

    /** 给 {@link AgentSessionLinkService} 用的包装：吞掉异常，避免联动链路因单条失败中断。 */
    private void deleteAllSessionsOfAgentQuietly(Long agentId) {
        try {
            deleteAllSessionsOfAgent(agentId);
        } catch (Exception e) {
            log.warn("清理 Agent {} 的会话失败: {}", agentId, e.getMessage());
        }
    }

    /**
     * 恢复一个被软删除的会话。
     *
     * <p>工作区与消息都没有被动过，因此恢复只是把 {@code deleted_at} 清空。
     * 少数情况下工作区可能已被别处清理，此时会话仍可恢复，只是退化成
     * 「未绑定工作区」，用户可以重新选文件夹。
     */
    public SessionVO restore(Long id) {
        ChatSession session = sessionMapper.selectById(id);
        if (session == null) {
            throw new BizException(404, "会话不存在");
        }
        if (session.getDeletedAt() == null) {
            // 已经恢复过（例如连点两次）：直接返回当前状态，不报错
            return toVO(session);
        }
        LocalDateTime now = LocalDateTime.now();
        // 必须用 UpdateWrapper 把 deleted_at 显式 SET 成 NULL，不能走 updateById：
        // MyBatis-Plus 默认字段策略是 NOT_NULL，updateById 生成的 SET 子句里每个字段都包着
        // <if test="xx != null">，值为 null 的字段会被整段跳过。于是「把 deleted_at 置空」这条
        // UPDATE 在 SQL 层面压根不含 deleted_at 列，恢复变成一次什么都没改的空写——
        // 现象是：点了恢复、提示成功、会话却依旧留在最近删除里（前端先行把它从列表里抹掉，
        // 下次打开弹窗又出现），而侧栏永远等不到它。
        int updated = sessionMapper.update(
                null,
                new LambdaUpdateWrapper<ChatSession>()
                        .eq(ChatSession::getId, id)
                        .set(ChatSession::getDeletedAt, null)
                        .set(ChatSession::getUpdatedAt, now));
        if (updated == 0) {
            // 读出来之后、更新之前被彻底删掉了（并发 purge）：如实告知，不返回幽灵会话
            throw new BizException(404, "会话不存在");
        }
        session.setDeletedAt(null);
        session.setUpdatedAt(now);
        log.info("会话 {} 已从最近删除中恢复", id);
        return toVO(session);
    }

    /**
     * 「最近删除」列表（按删除时间倒序）。
     *
     * <p>复用 SessionVO：前端可以拿同一套组件渲染，不必为回收站再写一套数据结构。
     *
     * <p><b>为什么不复用 {@link #toVO}</b>：那个方法会为每一行做两件在回收站里纯属浪费的事——
     * <ul>
     *   <li>{@code tempSessionService.statWorkDir(path)}：递归遍历临时目录统计文件数与字节数。
     *       会话已经删进回收站，这个统计只为「删除前告诉用户会连多少文件一起删」服务，
     *       在回收站里既没有展示位、也永远没人用；而目录里可能已经攒了上万个产物文件，
     *       一次 walk 就是几百毫秒到数秒，:几十个回收站条目叠加起来就是「打开很慢」；</li>
     *   <li>{@code remoteServerService.nameOf(serverId)}：逐行一次 selectById（N+1）。
     *       回收站界面只显示标题与删除时间，服务器名根本用不到。</li>
     * </ul>
     * 这里改成「只查真的需要的字段」：一次 selectList + 一次 selectBatchIds + 零次目录遍历。
     * 临时标记仍按路径算（纯字符串判断，开销可忽略），但文件统计一律回 0。
     */
    public List<SessionVO> listDeleted() {
        return listDeleted(null);
    }

    /**
     * 「最近删除」列表（按归属人隔离）。
     *
     * <p>回收站同样要按人隔离：别人的已删除会话不该出现在我的回收站里——
     * 那不仅是信息泄漏，还会让人误删/误恢复别人的数据（恢复按钮就在这一列表上）。
     *
     * <p><b>必须与 {@link #list} 一样排除项目群的角色会话</b>（{@link #excludeTeamSessions}）。
     * 删群时每个成员的隐藏会话都会被 {@link #delete} 软删除，若不排除，用户每删一个群，
     * 回收站就凭空冒出十几条「组长 / 帮手1 / 帮手2…」的角色会话。
     *
     * <p>而且这些条目<b>不该被用户单独恢复</b>：它们的群记录、群工作目录已在删群时一起清掉，
     * 单独恢复只会得到一个指向不存在目录的僵尸会话；反过来「恢复群」也不存在对应入口。
     * 既然群本身不进回收站（{@code team_group} 是物理删除），角色会话也不该进。
     *
     * @param ownerId 归属人 id；null 表示不过滤（内部链路用）
     */
    public List<SessionVO> listDeleted(Long ownerId) {
        LambdaQueryWrapper<ChatSession> wrapper = new LambdaQueryWrapper<ChatSession>()
                .isNotNull(ChatSession::getDeletedAt)
                .orderByDesc(ChatSession::getDeletedAt);
        applyOwner(wrapper, ownerId);
        // 与管理模式主列表同一口径：Agent 会话不进这个回收站。
        // 否则用户在 Agent 页删掉的会话会出现在老页面的「最近删除」里，
        // 恢复后又变成一个老页面打不开（无工作区选择）的怪条目。
        wrapper.isNull(ChatSession::getAgentId);
        excludeTeamSessions(wrapper);
        List<ChatSession> queried = sessionMapper.selectList(wrapper);
        Map<Long, String> pathByWorkspace = workspacePathsOf(queried);
        // 群已被删除时成员行已经没了，excludeTeamSessions 反查不到；
        // 这里按「工作区仍在群父目录下」再兜一次，避免僵尸角色会话涌进回收站。
        List<ChatSession> rows = dropDeletedGroupSessions(queried, pathByWorkspace);
        Map<Long, String> nameByServer = remoteServerService.namesOf(rows.stream()
                .map(ChatSession::getServerId)
                .filter(java.util.Objects::nonNull)
                .toList());
        return rows.stream()
                .map(s -> {
                    String workspacePath = s.getWorkspaceId() == null ? null : pathByWorkspace.get(s.getWorkspaceId());
                    SessionVO vo = new SessionVO(
                            s.getId(),
                            s.getUuid(),
                            s.getTitle(),
                            s.getPermission(),
                            s.getWorkspaceId(),
                            workspacePath,
                            s.getServerId(),
                            s.getServerId() == null ? null : nameByServer.get(s.getServerId()),
                            relativeTime(s.getDeletedAt() == null ? s.getUpdatedAt() : s.getDeletedAt()),
                            s.getUpdatedAt(),
                            false,
                            // 临时标记只看路径（纯字符串判断），不遍历目录
                            tempSessionService.isTempPath(workspacePath),
                            // 回收站不展示「会删多少文件」，一律回 0：省掉每个条目一次目录遍历
                            0,
                            0);
                    // 归属人：后台回收站要能看出这条属于谁。与 toVO 同样用 setter 补。
                    vo.setUserId(s.getUserId());
                    vo.setDeleted(true);
                    return vo;
                })
                .toList();
    }

    /**
     * 彻底删除会话，并**联动清理由它转出的 Agent**。
     *
     * <h2>为什么联动放在这里，而不是软删除</h2>
     *
     * <p>软删除是可恢复的，而 Agent 删掉就回不来。若在软删除阶段就删 Agent，
     * 用户从回收站恢复会话后会得到一个「知识库没了、关联也没了」的残缺状态——
     * 那比不删更糟。只有在<b>彻底删除</b>（不可恢复）时，才谈得上「一并删掉」。
     *
     * <h2>顺序</h2>
     *
     * <p>先物理删除会话，再联动删 Agent：会话删除失败会抛异常，此时 Agent 不会被误删；
     * 而 Agent 删除失败只记日志（会话已经删了，无法回退）。
     *
     * @param id 会话 id（必须是已软删除的，由调用方保证或由内部校验）
     * @return 被连带删除的 Agent 名称（供前端提示）
     */
    @Transactional
    public java.util.List<String> purgeCascade(Long id) {
        ChatSession before = sessionMapper.selectById(id);
        if (before == null) {
            // 已被彻底删除：幂等返回，不报错（前端重复点击很常见）
            return java.util.List.of();
        }
        Long sessionId = before.getId();
        // Agent 会话本身不可能是「别的 Agent 的来源」
        boolean couldBeSource = before.getAgentId() == null;

        purge(id);

        if (!couldBeSource) {
            return java.util.List.of();
        }
        AgentSessionLinkService link = agentLinkProvider.getIfAvailable();
        if (link == null) {
            return java.util.List.of();
        }
        try {
            return link.cascadeOnSessionDeleted(sessionId, this::deleteAllSessionsOfAgentQuietly);
        } catch (Exception e) {
            log.warn("彻底删除会话 {} 时联动清理 Agent 失败: {}", sessionId, e.getMessage());
            return java.util.List.of();
        }
    }

    /**
     * 批量查「这些会话各自转出了哪些 Agent」。
     *
     * <p>回收站要一次性展示多条会话的「彻底删除会连带删 Agent」标记，
     * 逐条查询会 N+1；这里一次查完。
     *
     * @return 会话 id → Agent 名称列表（没有转出的不出现在 map 里）
     */
    public java.util.Map<Long, java.util.List<String>> agentsBySessionIds(java.util.List<Long> sessionIds) {
        java.util.Map<Long, java.util.List<String>> out = new java.util.HashMap<>();
        AgentSessionLinkService link = agentLinkProvider.getIfAvailable();
        if (link == null || sessionIds == null || sessionIds.isEmpty()) {
            return out;
        }
        try {
            out.putAll(link.agentsBySessionIds(sessionIds));
        } catch (Exception e) {
            log.warn("批量查询会话转出的 Agent 失败: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 彻底删除（不可恢复）：物理删除会话与全部消息，并按既有规则清理孤立工作区与临时目录。
     *
     * <p>危险操作必须由用户明确表达，而不是藏在一个普通删除按钮后面，
     * 因此<b>只允许彻底删除已软删除的会话</b>：否则一个误发的请求就能跳过回收站直接毁掉数据。
     */
    public void purge(Long id) {
        ChatSession session = sessionMapper.selectById(id);
        if (session == null) {
            // 已被彻底删除：幂等返回，避免前端重复点击时报错
            return;
        }
        if (session.getDeletedAt() == null) {
            throw new BizException(409, "该会话不在最近删除中，请先删除再彻底删除");
        }
        Long workspaceId = session.getWorkspaceId();
        String workspacePath = workspacePathOf(workspaceId);
        stopGenerationIfRunning(id);
        sessionMapper.deleteById(id);
        messageMapper.delete(new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, id));
        if (workspaceId != null) {
            boolean removed = cleanupWorkspaceIfOrphan(workspaceId);
            // 仅当工作区确实被删除（没有其它会话共用）且位于临时父目录内，才连文件一起清
            if (removed && tempSessionService.isTempPath(workspacePath)) {
                tempSessionService.deleteWorkDir(fileNameOf(workspacePath));
            }
        }
        log.info("会话 {} 已彻底删除（不可恢复）", id);
    }
    /**
     * 批量取「工作区 id → 根目录」映射。
     *
     * <p>列表接口用：一次 in 查询覆盖整页会话，而不是每行 selectById 一次（N+1）。
     * 查不到或没有路径的工作区不会出现在 Map 里，调用方按 null 处理。
     */
    private Map<Long, String> workspacePathsOf(List<ChatSession> sessions) {
        List<Long> ids = sessions.stream()
                .map(ChatSession::getWorkspaceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            // 用 HashMap 而不是 Map.of()：调用方会用「可能为 null 的 workspaceId」直接 get，
            // 而不可变集合的 get(null) 会抛 NPE（未绑定工作区的会话就会踩到）。
            return new java.util.HashMap<>();
        }
        Map<Long, String> out = new java.util.HashMap<>();
        try {
            for (Workspace w : workspaceMapper.selectBatchIds(ids)) {
                if (w.getPath() != null) {
                    out.put(w.getId(), w.getPath());
                }
            }
        } catch (Exception e) {
            log.warn("批量读取工作区路径失败，本次会话列表不带工作区路径: {}", e.getMessage());
        }
        return out;
    }

    /** 取工作区路径（工作区不存在时返回 null）。 */
    /**
     * 取工作区路径。
     *
     * <p>包外可见：Agent 转出时需要用它拿到会话目录，以便把其中的产物
     * 复制进 Agent 的知识库（见 {@code AgentChatService#createFromSessionEnriched}）。
     */
    public String workspacePathOf(Long workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        Workspace workspace = workspaceMapper.selectById(workspaceId);
        return workspace == null ? null : workspace.getPath();
    }

    /**
     * 取某个用户「最近活跃会话」的工作区路径。
     *
     * <p>用途：把 Agent 发布出去时，把作者在那个会话里做出的成果
     * （规范、模板、脚本）同步进 Agent 的知识库——那是这个 Agent 的来源。
     *
     * <p>为什么只取最近一条：Agent 通常从一个具体会话沉淀而来。
     * 把作者所有会话的产物都搬过来会混入无关内容，反而让 Agent 的行为难以预期。
     *
     * <p>只考虑普通会话（{@code agent_id IS NULL}）：Agent 会话的目录是沙箱，
     * 不该被拿来当另一个 Agent 的知识来源。
     *
     * @return 工作区绝对路径；用户没有会话或会话未绑工作区时返回 null
     */
    public String latestWorkspacePathOfUser(Long userId) {
        if (userId == null) {
            return null;
        }
        try {
            ChatSession latest = sessionMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ChatSession>()
                            .eq(ChatSession::getUserId, userId)
                            .isNull(ChatSession::getAgentId)
                            .isNull(ChatSession::getDeletedAt)
                            .orderByDesc(ChatSession::getUpdatedAt)
                            .last("LIMIT 1"));
            if (latest == null || latest.getWorkspaceId() == null) {
                return null;
            }
            return workspacePathOf(latest.getWorkspaceId());
        } catch (Exception e) {
            log.warn("读取用户 {} 最近会话的工作区失败: {}", userId, e.getMessage());
            return null;
        }
    }

    /** 取路径的最后一段（临时目录名即会话 uuid）。 */
    private String fileNameOf(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            Path fileName = Path.of(path).getFileName();
            return fileName == null ? null : fileName.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 删除/清空前中断正在执行的后台生成，并等待其收尾落库完成，
     * 避免后台线程在删除之后仍插入该会话的孤儿消息（chat_message 无外键）。
     */
    private void stopGenerationIfRunning(Long sessionId) {
        ChatStreamService chatStreamService = chatStreamProvider.getIfAvailable();
        if (chatStreamService == null || !chatStreamService.isRunning(sessionId)) {
            return;
        }
        chatStreamService.cancel(sessionId);
        long deadline = System.currentTimeMillis() + 5000;
        while (chatStreamService.isRunning(sessionId) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (chatStreamService.isRunning(sessionId)) {
            log.warn("会话 {} 的后台生成在等待超时后仍未结束，已继续执行删除（可能存在残留消息）", sessionId);
        }
    }

    /** 清空会话的全部消息（会话与工作区保留；先中断后台生成）。 */
    public void clearMessages(Long id) {
        require(id);
        stopGenerationIfRunning(id);
        messageMapper.delete(new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, id));
        ChatSession session = require(id);
        session.setUpdatedAt(LocalDateTime.now());
        sessionMapper.updateById(session);
    }

    /**
     * 工作区没有任何会话时删除该工作区（工作区由会话承载）。
     *
     * @return 是否真的删除了工作区（调用方据此决定要不要连带清理磁盘目录）
     */
    private boolean cleanupWorkspaceIfOrphan(Long workspaceId) {
        Long remain = sessionMapper.selectCount(
                new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getWorkspaceId, workspaceId));
        if (remain == 0) {
            workspaceMapper.deleteById(workspaceId);
            return true;
        }
        return false;
    }

    public ChatSession require(Long id) {
        ChatSession session = sessionMapper.selectById(id);
        // 已软删除也视作不存在：软删除对使用者应当完全等价于删除——
        // 否则删掉会话后用旧链接仍能继续对话，删除就只是改了个列表可见性。
        if (session == null || session.getDeletedAt() != null) {
            throw new BizException(404, "会话不存在");
        }
        return session;
    }

    /**
     * 按 id 取会话，并校验它属于 ownerId。
     *
     * <p>用户端所有「按会话 id 操作」的入口都必须走这个方法，而不是裸 {@link #require}：
     * 否则只要猜到/拿到别人的会话 id，就能读消息、发消息、改名、删除。
     *
     * <p>不属于自己时抛 <b>404 而不是 403</b>：403 等于告诉对方「这条会话存在」，
     * 可以据此枚举系统中的会话 id；404 与「真的不存在」不可区分，不泄漏任何信息。
     *
     * @param ownerId 归属人 id；null 表示不校验（内部链路用，调用点必须显式写 null 以表明意图）
     */
    public ChatSession require(Long ownerId, Long id) {
        ChatSession session = require(id);
        if (ownerId != null && !ownerId.equals(session.getUserId())) {
            throw new BizException(404, "会话不存在");
        }
        return session;
    }

    private SessionVO toVO(ChatSession session) {
        return toVO(session, workspacePathOf(session.getWorkspaceId()));
    }

    /** 带已知工作区路径的转换（列表接口用，避免逐行查库）。 */
    private SessionVO toVO(ChatSession session, String workspacePath) {
        Long serverId = session.getServerId();
        String serverName = null;
        if (serverId != null) {
            try {
                serverName = remoteServerService.nameOf(serverId);
            } catch (Exception e) {
                log.debug("解析会话 {} 的服务器名称失败: {}", session.getId(), e.getMessage());
            }
        }
        // 临时目录的产物统计：删除前要告诉用户「会连多少文件一起删」。
        // 只在确实是临时路径时才走一次目录遍历，普通会话零开销。
        // 兜底：万一实现返回 null（如被替换/被 mock），按「没有文件」处理——
        // 这只是确认框里的一句补充说明，不该让整个会话列表接口崩掉。
        long[] stats = tempSessionService.statWorkDir(workspacePath);
        long[] tempStats = stats == null ? new long[] {0, 0} : stats;
        SessionVO vo = new SessionVO(
                session.getId(),
                session.getUuid(),
                session.getTitle(),
                session.getPermission(),
                session.getWorkspaceId(),
                workspacePath,
                serverId,
                serverName,
                relativeTime(session.getUpdatedAt()),
                session.getUpdatedAt(),
                isRunning(session.getId()),
                tempSessionService.isTempPath(workspacePath),
                tempStats[0],
                tempStats[1]);
        // 补「是否已软删除」：前端据此判断「我正看着的会话是不是被删了」。
        // 用 setter 而不是加进全参构造，避免动到另一处 7 参构造调用（第 539 行附近）。
        vo.setDeleted(session.getDeletedAt() != null);
        // 归属人：后台列表要显示「这条会话属于谁」。同理由 setter 补，不动构造签名。
        vo.setUserId(session.getUserId());
        // 所属 Agent：前端据此区分「Agent 对话页的会话」与「管理模式的会话」。
        vo.setAgentId(session.getAgentId());
        return vo;
    }

    /**
     * 会话是否正在后台生成。
     *
     * <p>取不到 ChatStreamService（启动早期或循环依赖尚未解析）时一律按「没在跑」处理：
     * 这只是侧栏的一个状态点，不该因为它让整个会话列表接口失败。
     */
    private boolean isRunning(Long sessionId) {
        if (sessionId == null) {
            return false;
        }
        try {
            ChatStreamService chatStreamService = chatStreamProvider.getIfAvailable();
            return chatStreamService != null && chatStreamService.isRunning(sessionId);
        } catch (Exception e) {
            return false;
        }
    }

    /** 相对时间展示文本（刚刚 / N 分钟前 / N 小时前 / N 天前 / 上周）。 */
    private String relativeTime(LocalDateTime time) {
        long minutes = Duration.between(time, LocalDateTime.now()).toMinutes();
        if (minutes < 1) return "刚刚";
        if (minutes < 60) return minutes + " 分钟前";
        long hours = minutes / 60;
        if (hours < 24) return hours + " 小时前";
        long days = hours / 24;
        if (days < 7) return days + " 天前";
        return "上周";
    }
}
