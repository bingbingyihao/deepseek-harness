package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.VersionControlProperties;
import com.deepseek.harness.business.tool.BackgroundProcessManager;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.common.EnvGuard;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 对话级本地版本管理：为每个工作区维护一个<b>独立于用户项目</b>的 git 仓库，
 * 每轮对话结束若工作区有文件变更就自动打一次快照提交，供前端按「对话前后」查看文件全文差异。
 *
 * <h2>为什么是「独立 git-dir + 外部 work-tree」</h2>
 * 如果直接在工作区里 {@code git init}，会在用户项目里凭空多出一个 {@code .git}：
 * 可能和用户自己的仓库打架、被导出 ZIP 与文件树看到、也会让「这个目录本来是什么样」变得不可逆。
 * 因此这里把仓库数据全部放到 {@link VersionControlProperties#getDir()} 下，
 * 工作区只以 {@code --work-tree} 的形式被读取，<b>一个字节都不会多出来</b>。
 *
 * <pre>
 *   {version-control.dir}/
 *     └── my-project-3f2a1c9d8b7e6a50/   ← 工作区路径的哈希 + 目录名（仅便于人工辨认）
 *           └── .git/                    ← 真正的仓库（含全部快照历史）
 * </pre>
 *
 * <h2>失败不传染</h2>
 * 没装 git、目录不可写、仓库被占用、文件太多太大……一律只记一条 warn 日志并跳过本次快照，
 * <b>绝不抛出到对话链路</b>：版本管理是旁路能力，不能因为它让对话变慢或失败。
 * 因此 {@link #beginTurn} / {@link #endTurn} 对外永不抛异常（内部自己兜住）。
 *
 * <h2>与「只读查询」的分界</h2>
 * 写操作（init / add / commit）只由服务端在对话轮次边界触发；
 * 前端接口只能读（{@link #status}、{@link #commits}、{@link #commitDetail}、{@link #fileDiff}），
 * 且当仓库不存在时直接返回「未初始化」，不会顺手 init、也不会改动磁盘上的任何东西。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VersionControlService {

    /** 默认数据目录名（与 CryptoService / TempSessionService 的兜底保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    /** 版本仓库根目录名（位于数据目录之下）。 */
    private static final String REPO_PARENT_NAME = "version-control";

    /** 提交信息里记录「这一轮属于哪个会话」的尾注键名。 */
    private static final String TRAILER_SESSION = "Session-Id:";

    /** 基线提交（仓库初始化时的完整快照）与对话快照的区分标记。 */
    private static final String TRAILER_KIND = "Kind:";
    /** 提交信息里记录「本次快照包含几个变更文件」的尾注键名（供列表接口直接读取）。 */
    private static final String TRAILER_FILES = "Files:";

    /**
     * 提交信息里记录「这条快照对应哪条助手消息」的尾注键名。
     *
     * <p>为什么需要：前端要把「本轮改动了 N 个文件」精确挂到产生改动的那条回复气泡下，
     * 而不是笼统挂在会话顶部。只靠 sessionId 无法区分同一会话里的多轮。
     */
    private static final String TRAILER_MESSAGE = "Message-Id:";

    private static final String SUBJECT_BASELINE = "初始快照（对话前基线）";

    /**
     * 「与当前工作区对比」的基线哨兵值。
     *
     * <p>用户在版本历史里除了看「某一轮改了什么」，还常想知道「这些快照之后工作区又改了什么」
     * （手工改过、或上一轮快照失败）。用工作区本身作为对比目标即可，不需要额外提交。
     */
    static final String WORKTREE = "worktree";

    /** git 的空树对象：根提交（无父）时用作对比基线，避免拼接出非法参数。 */
    private static final String EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904";

    private final HarnessProperties harnessProperties;

    private final VersionControlProperties props;

    /** 每个仓库一把锁：同一工作区被多个会话共用时，避免 git index.lock 冲突。 */
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** git 可用性探测结果缓存（null 表示尚未探测）。 */
    private final AtomicReference<Boolean> gitAvailable = new AtomicReference<>();

    // ===================================================================
    // 一、对话链路钩子（永不抛异常）
    // ===================================================================

    /**
     * 一轮对话开始：确保该工作区的版本仓库存在（等同于「初始时执行 git init」）。
     *
     * <p>若仓库刚建好且工作区里已有文件，会先打一次<b>基线提交</b>，
     * 这样本轮对话产生的变更才有「改之前长什么样」可以对比。
     *
     * @param sessionId 会话 id（仅用于日志）
     * @param workspacePath 工作区根目录（会话绑定为空时传 null/空白，直接跳过）
     */
    public void beginTurn(Long sessionId, String workspacePath) {
        if (!props.isEnabled()) {
            return;
        }
        try {
            Path workspace = requireWorkspaceQuietly(workspacePath);
            if (workspace == null) {
                return;
            }
            ensureRepo(workspace);
            // 仓库为空（首次）时补一次基线提交：让「第一轮对话改了什么」也有对比基准
            if (countCommits(workspace) == 0) {
                commit(workspace, SUBJECT_BASELINE, sessionId, null, "baseline");
            }
        } catch (Exception e) {
            log.warn("会话 {} 的版本管理基线准备失败（已跳过，不影响对话）: {}", sessionId, brief(e));
        }
    }

    /**
     * 一轮对话结束：工作区有变更就提交一次快照；没有变更则不产生空提交。
     *
     * <p>不带助手消息 id 的重载（历史调用方与单测使用）：快照不会关联到具体的回复气泡。
     *
     * @return 本次是否真的提交了（仅用于日志/测试断言，失败时为 false）
     */
    public boolean endTurn(Long sessionId, String sessionTitle, String workspacePath) {
        return endTurn(sessionId, null, sessionTitle, workspacePath);
    }

    /**
     * 一轮对话结束：工作区有变更就提交一次快照，并把快照关联到该轮的助手消息。
     *
     * @param sessionId 会话 id（写入提交尾注，供「按会话查快照」筛选）
     * @param messageId 本轮落库的助手消息 id（可选）：前端据此把「N 个文件变更」的提示
     *                  精确挂到产生改动的那条回复下，而不是笼统地挂在会话上
     * @return 本次是否真的提交了（失败或无变更时为 false）
     */
    public boolean endTurn(Long sessionId, Long messageId, String sessionTitle, String workspacePath) {
        if (!props.isEnabled()) {
            return false;
        }
        try {
            Path workspace = requireWorkspaceQuietly(workspacePath);
            if (workspace == null) {
                return false;
            }
            ensureRepo(workspace);
            String subject = turnSubject(sessionId, sessionTitle);
            boolean committed = commit(workspace, subject, sessionId, messageId, "turn");
            if (committed) {
                log.info("会话 {} 的对话快照已提交: {}", sessionId, subject);
            } else {
                log.debug("会话 {} 本轮无文件变更，未产生快照", sessionId);
            }
            return committed;
        } catch (Exception e) {
            log.warn("会话 {} 的对话快照提交失败（已跳过，不影响对话）: {}", sessionId, brief(e));
            return false;
        }
    }

    /** 提交标题：会话号 + 标题摘要，便于在历史列表里一眼认出是哪一轮。 */
    private String turnSubject(Long sessionId, String sessionTitle) {
        String title =
                sessionTitle == null ? "" : sessionTitle.replaceAll("\\s+", " ").trim();
        if (title.length() > 60) {
            title = title.substring(0, 60) + "…";
        }
        String prefix = sessionId == null ? "对话快照" : "对话快照 #" + sessionId;
        return title.isEmpty() ? prefix : prefix + " · " + title;
    }

    // ===================================================================
    // 二、只读查询（供前端展示，不写盘）
    // ===================================================================

    /**
     * 版本管理当前状态：是否启用、git 是否可用、该工作区是否已有快照仓库、快照数量与最近一次。
     *
     * <p>刻意<b>不</b>在此处 init 仓库：前端只是打开看一下，不应该在目录里创建任何东西。
     */
    public Map<String, Object> status(String workspacePath) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", props.isEnabled());
        boolean available = gitAvailable();
        out.put("gitInstalled", available);
        if (!available) {
            out.put("installed", false);
            out.put("repoPath", null);
            out.put("commitCount", 0);
            out.put("latest", null);
            return out;
        }
        Path workspace = requireWorkspaceQuietly(workspacePath);
        if (workspace == null) {
            out.put("installed", false);
            out.put("repoPath", null);
            out.put("commitCount", 0);
            out.put("latest", null);
            return out;
        }
        Path repo = repoRoot(workspace);
        boolean initialized = Files.isDirectory(gitDir(repo));
        out.put("installed", initialized);
        out.put("repoPath", initialized ? repo.toString() : null);
        out.put("repoRelativeHint", ".git 位于数据目录，不污染工作区");
        if (!initialized) {
            out.put("commitCount", 0);
            out.put("latest", null);
            return out;
        }
        int count = countCommits(workspace);
        out.put("commitCount", count);
        List<Map<String, Object>> latest = commits(workspace.toString(), 1);
        out.put("latest", latest.isEmpty() ? null : latest.get(0));
        // 工作区当前是否还有未入快照的改动（用户手动改过、或上一轮异常未提交）
        out.put("dirtyFiles", dirtyCount(workspace));
        return out;
    }

    /**
     * 快照列表（新的在前）。
     *
     * @param limit 期望条数，<=0 时取配置默认值，且不超过 {@link VersionControlProperties#getMaxCommits()}
     */
    public List<Map<String, Object>> commits(String workspacePath, int limit) {
        Path workspace = requireWorkspaceQuietly(workspacePath);
        if (workspace == null) {
            return List.of();
        }
        Path repo = repoRoot(workspace);
        if (!Files.isDirectory(gitDir(repo))) {
            return List.of();
        }
        int max = props.getMaxCommits() > 0 ? props.getMaxCommits() : 200;
        int effective = limit <= 0 ? max : Math.min(limit, max);
        // \x1f 分隔字段、\x1e 分隔记录：提交信息里可能有多行正文，普通换行切分不可靠
        String format = "%H%x1f%h%x1f%at%x1f%s%x1f%b%x1e";
        GitResult r = git(workspace, List.of("log", "-n", String.valueOf(effective), "--pretty=format:" + format));
        if (!r.ok() || r.text().isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String record : r.text().split("\u001e")) {
            if (record.isBlank()) {
                continue;
            }
            String[] parts = record.split("\u001f", -1);
            if (parts.length < 5) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            String full = parts[0].trim();
            item.put("hash", full);
            item.put("shortHash", parts[1].trim());
            item.put("time", formatTime(parts[2].trim()));
            item.put("subject", parts[3]);
            String body = parts[4];
            item.put("baseline", SUBJECT_BASELINE.equals(parts[3]) || body.contains(TRAILER_KIND + " baseline"));
            item.put("sessionId", trailerValue(body, TRAILER_SESSION));
            // 关联的助手消息 id：前端据此把「本轮改动了 N 个文件」挂到产生改动的那条回复下
            item.put("messageId", longTrailer(body, TRAILER_MESSAGE));
            // 变更文件数：直接取自提交正文里的 `Files: N` 尾注（见 commit(...)），
            // 这样列表接口不必为每条快照再跑一次 git show——聊天区域的「本轮 N 个文件变更」
            // 提示才能一次请求拿到。旧提交没有该尾注时返回 null，由前端降级处理。
            item.put("fileCount", intTrailer(body, TRAILER_FILES));
            item.put("message", body.isBlank() ? parts[3] : parts[3] + "\n\n" + body.strip());
            out.add(item);
        }
        return out;
    }

    /**
     * 某个会话产生过的对话快照（新的在前），供聊天区域展示「本轮改动了哪些文件」。
     *
     * <p>刻意排除基线快照：它记录的是「对话前长什么样」，不属于任何一轮的产出，
     * 若一并返回，首轮会被读成「本轮改了 N 个文件」。
     *
     * <p>只读且不初始化仓库：仓库不存在时安静返回空列表（前端据此不显示任何提示）。
     *
     * @param sessionId 会话 id（null 直接返回空列表）
     * @param limit 最多返回条数，<=0 表示不再额外限制（仍受配置 max-commits 约束）
     */
    public List<Map<String, Object>> commitsBySession(String workspacePath, Long sessionId, int limit) {
        if (sessionId == null) {
            return List.of();
        }
        String target = String.valueOf(sessionId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> commit : commits(workspacePath, 0)) {
            if (Boolean.TRUE.equals(commit.get("baseline"))) {
                continue;
            }
            if (!target.equals(String.valueOf(commit.get("sessionId")))) {
                continue;
            }
            out.add(commit);
            if (limit > 0 && out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    /**
     * 单个快照的详情：改了哪些文件、每个文件是新增/修改/删除、增删行数（与该提交的父提交对比）。
     *
     * @param hash 提交哈希（也接受短哈希）；校验为十六进制，避免拼出别的 git 参数
     */
    public Map<String, Object> commitDetail(String workspacePath, String hash) {
        return commitDetail(workspacePath, hash, null);
    }

    /**
     * 单个快照的详情，支持指定「对比基线」。
     *
     * @param hash 目标提交哈希（也接受短哈希）
     * @param base 对比基线：null/空白 = 该提交的父提交（即「这一轮改了什么」）；
     *             十六进制哈希 = 与任意历史快照对比（「从那次到现在改了什么」）；
     *             {@code worktree} = 与当前工作区对比（「这些快照之后又改了什么」）
     */
    public Map<String, Object> commitDetail(String workspacePath, String hash, String base) {
        String safeHash = requireHash(hash);
        String safeBase = requireBase(base);
        Path workspace = requireWorkspaceQuietly(workspacePath);
        if (workspace == null) {
            return Map.of();
        }
        Path repo = repoRoot(workspace);
        if (!Files.isDirectory(gitDir(repo))) {
            return Map.of();
        }
        // 与工作区对比时：git diff <hash> 只有一侧参数，另一侧默认就是工作区；
        // 此时绝不能把 "worktree" 本身传给 git（它不是合法对象，命令会直接失败）。
        boolean againstWorktree = WORKTREE.equals(safeBase);
        String baseArg = againstWorktree ? null : safeBase;
        if (!againstWorktree && baseArg == null) {
            baseArg = parentOf(workspace, safeHash);
        }
        List<String> diffArgs = new ArrayList<>(List.of("diff", "--numstat", "-z"));
        List<String> statusArgs = new ArrayList<>(List.of("diff", "--name-status", "-z"));
        if (againstWorktree) {
            // git diff <hash>：从该快照到磁盘上的当前内容
            diffArgs.add(safeHash);
            statusArgs.add(safeHash);
        } else {
            // 根提交（无父）时用空树对比，等价于「这些文件相对空仓库都是新增」
            String from = baseArg != null ? baseArg : EMPTY_TREE;
            diffArgs.add(from);
            statusArgs.add(from);
            diffArgs.add(safeHash);
            statusArgs.add(safeHash);
        }
        GitResult numstat = git(workspace, diffArgs);
        GitResult nameStatus = git(workspace, statusArgs);
        Map<String, int[]> stats = parseNumstat(numstat.text());
        List<Map<String, Object>> files = new ArrayList<>();
        String raw = nameStatus.text();
        String[] tokens = raw.split("\u0000", -1);
        int i = 0;
        while (i < tokens.length) {
            String status = tokens[i] == null ? "" : tokens[i].trim();
            if (status.isEmpty()) {
                i++;
                continue;
            }
            // 重命名/复制：`R100\0old\0new\0`，其余状态是 `M\0path\0`
            boolean twoPaths = status.startsWith("R") || status.startsWith("C");
            String path = i + 1 < tokens.length ? tokens[i + 1] : "";
            String displayPath = path;
            if (twoPaths && i + 2 < tokens.length) {
                displayPath = tokens[i + 2];
                i += 3;
            } else {
                i += 2;
            }
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("path", displayPath);
            file.put("oldPath", twoPaths ? path : null);
            file.put("status", normalizeStatus(status));
            int[] stat = stats.get(displayPath);
            file.put("additions", stat == null ? 0 : Math.max(stat[0], 0));
            file.put("deletions", stat == null ? 0 : Math.max(stat[1], 0));
            // 只有 numstat 明确给了 "-\t-" 才算二进制；单纯「统计缺失」（如重命名行）不算
            file.put("binary", stat != null && stat[0] < 0 && stat[1] < 0);
            files.add(file);
        }
        // 按路径排序：git 的输出顺序不保证稳定，固定顺序便于阅读与对比
        files.sort(java.util.Comparator.comparing(f -> String.valueOf(f.get("path"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hash", safeHash);
        out.put("base", baseArg);
        out.put("files", files);
        out.put("fileCount", files.size());
        int additions = 0;
        int deletions = 0;
        for (Map<String, Object> file : files) {
            additions += (int) file.getOrDefault("additions", 0);
            deletions += (int) file.getOrDefault("deletions", 0);
        }
        out.put("additions", additions);
        out.put("deletions", deletions);
        return out;
    }

    /**
     * 某个快照里单个文件的<b>全文前后内容</b>（前端用 diff 组件做「整份文件对比」）。
     *
     * <p>为什么直接给全文而不是 unified diff：前端要展示的是文件整体变化，
     * 由 diff 组件按前后两份文本自行对齐更可靠（尤其跨多段改动、大段移动的场景）。
     *
     * @return { path, status, before, after, truncated, binary }
     */
    public Map<String, Object> fileDiff(String workspacePath, String hash, String path) {
        return fileDiff(workspacePath, hash, path, null);
    }

    /**
     * 同 {@link #fileDiff(String, String, String)}，但可指定对比基线。
     *
     * @param base null/空白 = 该提交的父提交；十六进制哈希 = 任意历史快照；
     *             {@code worktree} = 当前工作区（此时 {@code hash} 作为「改动前」那一侧）
     */
    public Map<String, Object> fileDiff(String workspacePath, String hash, String path, String base) {
        String safeHash = requireHash(hash);
        String safeBase = requireBase(base);
        String relative = requireRelativePath(path);
        Path workspace = requireWorkspaceQuietly(workspacePath);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", relative);
        if (workspace == null) {
            throw new BizException(404, "工作区目录不存在或不可访问，无法查看快照");
        }
        if (!Files.isDirectory(gitDir(repoRoot(workspace)))) {
            throw new BizException(404, "该工作区还没有版本快照");
        }
        // 与工作区对比时：改前 = 指定快照（通常是最近一次），改后 = 磁盘上的当前内容
        boolean againstWorktree = WORKTREE.equals(safeBase);
        String baseHash = safeBase != null && !againstWorktree ? safeBase : parentOf(workspace, safeHash);
        // showFile 返回 null 表示该提交里没有这个文件（新增/删除的那一侧）
        String before = againstWorktree
                ? showFile(workspace, safeHash, relative)
                : baseHash == null ? null : showFile(workspace, baseHash, relative);
        String after =
                againstWorktree ? readWorktreeFile(workspace, relative) : showFile(workspace, safeHash, relative);
        boolean binary = looksBinary(before) || looksBinary(after);
        int limit = props.getMaxDiffChars() > 0 ? props.getMaxDiffChars() : 400_000;
        boolean truncated = (before != null && before.length() > limit) || (after != null && after.length() > limit);
        String beforeText = before == null ? "" : before;
        String afterText = after == null ? "" : after;
        if (truncated) {
            beforeText = truncate(beforeText, limit);
            afterText = truncate(afterText, limit);
        }
        out.put("before", binary ? "" : beforeText);
        out.put("after", binary ? "" : afterText);
        out.put("beforeEmpty", before == null);
        out.put("afterEmpty", after == null);
        out.put("binary", binary);
        out.put("truncated", truncated);
        out.put("status", fileStatus(before, after));
        out.put("limit", limit);
        return out;
    }

    /** 依据「父提交 / 本提交」中是否存在该文件，推出 A（新增）/ D（删除）/ M（修改）。 */
    private String fileStatus(String before, String after) {
        if (before == null) {
            return "A";
        }
        if (after == null) {
            return "D";
        }
        return "M";
    }

    // ===================================================================
    // 三、仓库与提交
    // ===================================================================

    /**
     * 确保版本仓库存在：目录建好、git init、写入排除规则。
     *
     * <p>幂等：已存在则只补齐排除规则（用户可能升级前后配置有变化）。
     */
    private void ensureRepo(Path workspace) throws IOException {
        Path repo = repoRoot(workspace);
        Path dir = gitDir(repo);
        if (!Files.isDirectory(dir)) {
            if (!props.isAutoInit()) {
                throw new IOException("版本仓库不存在且未开启自动初始化（harness.version-control.auto-init=false）");
            }
            Files.createDirectories(repo);
            GitResult r = gitRaw(workspace, repo, List.of("init", "--quiet", repo.toString()));
            if (!r.ok()) {
                throw new IOException("git init 失败: " + r.text());
            }
            log.info("已为工作区 {} 初始化本地版本仓库 {}", workspace, dir);
        }
        writeExcludes(repo);
    }

    /**
     * 提交当前工作区状态的快照；无变更时不提交。
     *
     * <p>流程：{@code add -A} → 检查变更文件数与单文件体积 → {@code commit}。
     * 变更规模超出配置上限时撤销暂存并放弃本次快照（宁可没有快照，也不要一个几万文件的历史）。
     */
    private boolean commit(Path workspace, String subject, Long sessionId, Long messageId, String kind) {
        ReentrantLock lock = lockOf(workspace);
        if (!lock.tryLock()) {
            log.warn("版本仓库正被其它会话占用，跳过本次快照: {}", workspace);
            return false;
        }
        try {
            GitResult add = git(workspace, List.of("add", "-A", "--", "."));
            if (!add.ok()) {
                log.warn("git add 失败，跳过本次快照: {}", add.text());
                return false;
            }
            List<String> staged = stagedFiles(workspace);
            if (staged.isEmpty()) {
                return false;
            }
            String reject = checkLimits(workspace, staged);
            if (reject != null) {
                log.warn("本次快照已放弃（{}）: {}", reject, workspace);
                resetIndex(workspace);
                return false;
            }
            StringBuilder body = new StringBuilder();
            body.append(TRAILER_KIND).append(' ').append(kind).append('\n');
            if (sessionId != null) {
                body.append(TRAILER_SESSION).append(' ').append(sessionId).append('\n');
            }
            if (messageId != null) {
                body.append(TRAILER_MESSAGE).append(' ').append(messageId).append('\n');
            }
            body.append(TRAILER_FILES).append(' ').append(staged.size()).append('\n');
            GitResult commit = git(
                    workspace,
                    List.of(
                            "commit",
                            "--quiet",
                            "--no-verify",
                            "--allow-empty-message",
                            "-m",
                            subject,
                            "-m",
                            body.toString()));
            if (!commit.ok()) {
                log.warn("git commit 失败，跳过本次快照: {}", commit.text());
                resetIndex(workspace);
                return false;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 变更规模体检：文件数、单文件体积超限时返回拒绝原因，正常返回 null。 */
    private String checkLimits(Path workspace, List<String> staged) {
        int maxFiles = props.getMaxFiles();
        if (maxFiles > 0 && staged.size() > maxFiles) {
            return "变更文件数 " + staged.size() + " 超过上限 " + maxFiles + "（可调 harness.version-control.max-files）";
        }
        long maxBytes = props.getMaxFileBytes();
        if (maxBytes > 0) {
            for (String relative : staged) {
                try {
                    Path file = workspace.resolve(relative).normalize();
                    if (!file.startsWith(workspace) || !Files.isRegularFile(file)) {
                        continue;
                    }
                    if (Files.size(file) > maxBytes) {
                        return "文件 " + relative + " 超过单文件上限 " + maxBytes
                                + " 字节（可调 harness.version-control.max-file-bytes）";
                    }
                } catch (IOException ignored) {
                    // 读不到大小就放行：git 自己会处理
                }
            }
        }
        return null;
    }

    /** 撤销暂存区（放弃本次快照时用，保证下一次 add 不会带着上次的残留）。 */
    private void resetIndex(Path workspace) {
        git(workspace, List.of("reset", "--quiet"));
    }

    /** 已暂存的文件相对路径列表。 */
    private List<String> stagedFiles(Path workspace) {
        GitResult r = git(workspace, List.of("diff", "--cached", "--name-only", "-z"));
        if (!r.ok() || r.text().isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : r.text().split("\u0000")) {
            if (!item.isBlank()) {
                out.add(item);
            }
        }
        return out;
    }

    /** 提交数量（仓库为空或读失败时返回 0）。 */
    private int countCommits(Path workspace) {
        GitResult r = git(workspace, List.of("rev-list", "--count", "HEAD"));
        if (!r.ok()) {
            return 0;
        }
        try {
            return Integer.parseInt(r.text().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 工作区当前有多少文件尚未进入快照（前端用于提示「有新改动尚未快照」）。 */
    private int dirtyCount(Path workspace) {
        GitResult r = git(workspace, List.of("status", "--porcelain"));
        if (!r.ok() || r.text().isBlank()) {
            return 0;
        }
        int count = 0;
        for (String line : r.text().split("\n")) {
            if (!line.isBlank()) {
                count++;
            }
        }
        return count;
    }

    /** 取某提交的父提交；根提交（无父）返回 null。 */
    private String parentOf(Path workspace, String hash) {
        GitResult r = git(workspace, List.of("rev-list", "--parents", "-n", "1", hash));
        if (!r.ok()) {
            return null;
        }
        String[] parts = r.text().trim().split("\\s+");
        return parts.length >= 2 ? parts[1] : null;
    }

    private String showFile(Path workspace, String hash, String relative) {
        GitResult r = git(workspace, List.of("show", hash + ":" + relative));
        return r.ok() ? r.text() : null;
    }

    /**
     * 读取工作区里某个文件的当前内容（「与当前工作区对比」时用）。
     *
     * <p>安全边界：路径必须仍在工作区之内（挡 {@code ..} 与绝对路径，{@link #requireRelativePath}
     * 已做一层，这里再校验一次解析结果），且只读文本、限制体积——与其余 diff 接口的口径一致。
     * 文件不存在时返回 null（表示「已删除」那一侧），读取失败同样返回 null 而不是抛异常。
     */
    private String readWorktreeFile(Path workspace, String relative) {
        try {
            Path file = workspace.resolve(relative).normalize();
            if (!file.startsWith(workspace) || !Files.isRegularFile(file)) {
                return null;
            }
            // 与 git show 的输出口径对齐：超过配置上限的文件不做对比，避免把大文件整个读进内存
            long limitBytes = Math.max(props.getMaxFileBytes(), 0);
            if (limitBytes > 0 && Files.size(file) > limitBytes) {
                return null;
            }
            byte[] raw = Files.readAllBytes(file);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 把工作区路径映射到独立的仓库目录：{目录名}-{路径哈希前 16 位}。 */
    private Path repoRoot(Path workspace) {
        String name = workspace.getFileName() == null
                ? "workspace"
                : sanitize(workspace.getFileName().toString());
        return baseDir().resolve(name + "-" + pathHash(workspace));
    }

    private Path gitDir(Path repoRoot) {
        return repoRoot.resolve(".git");
    }

    /** 版本仓库根目录（{@code harness.version-control.dir}，留空落到数据目录下）。 */
    private Path baseDir() {
        String configured = props.getDir();
        if (StringUtils.hasText(configured)) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }
        String dataDir = harnessProperties.getDataDir();
        Path root = StringUtils.hasText(dataDir)
                ? Path.of(dataDir.trim())
                : Path.of(System.getProperty("user.home"), DEFAULT_DATA_DIR);
        return root.resolve(REPO_PARENT_NAME).toAbsolutePath().normalize();
    }

    /** 路径哈希：同一目录跨重启映射到同一个仓库目录（用真实路径，避免符号链接造成两份历史）。 */
    private String pathHash(Path workspace) {
        String key = workspace.toString();
        try {
            key = workspace.toRealPath().toString();
        } catch (IOException ignored) {
            // 目录不可解析时退回规范化路径
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] raw = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", raw[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    /** 目录名安全化：只保留可读字符，避免特殊字符出现在仓库路径里。 */
    private String sanitize(String name) {
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.isBlank()) {
            cleaned = "workspace";
        }
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }

    /**
     * 写入 {@code info/exclude}：排除依赖/构建产物与常见系统垃圾。
     *
     * <p>用 exclude 而不是工作区里的 .gitignore：后者会污染用户项目目录。
     */
    private void writeExcludes(Path repoRoot) throws IOException {
        Path infoDir = gitDir(repoRoot).resolve("info");
        Files.createDirectories(infoDir);
        StringBuilder sb = new StringBuilder();
        sb.append("# DeepSeek Harness 对话快照自动生成的排除规则（不影响工作区里的文件）\n");
        List<String> patterns = props.getExcludes();
        if (patterns != null) {
            for (String pattern : patterns) {
                if (pattern != null && !pattern.isBlank()) {
                    sb.append(pattern.trim()).append('\n');
                }
            }
        }
        Files.writeString(infoDir.resolve("exclude"), sb.toString(), StandardCharsets.UTF_8);
    }

    private ReentrantLock lockOf(Path workspace) {
        return locks.computeIfAbsent(repoRoot(workspace).toString(), k -> new ReentrantLock());
    }

    // ===================================================================
    // 四、git 执行与解析
    // ===================================================================

    /** git 调用结果。 */
    private record GitResult(boolean ok, String text) {}

    /**
     * 在工作区视角下执行一条 git 命令（仓库由 {@code --git-dir} / {@code --work-tree} 指向）。
     *
     * <p>参数全部由服务端固定构造（提交哈希经十六进制校验、文件路径经相对路径校验），
     * 不接受任何未校验的外部输入，因此不存在参数注入面。
     */
    private GitResult git(Path workspace, List<String> args) {
        return gitRaw(workspace, repoRoot(workspace), args);
    }

    private GitResult gitRaw(Path workspace, Path repo, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(gitExecutable());
        // 关键：git-dir 与 work-tree 分离，工作区里不会出现 .git
        Path dir = gitDir(repo);
        if (Files.isDirectory(dir)) {
            cmd.add("--git-dir=" + dir);
            cmd.add("--work-tree=" + workspace);
        }
        cmd.add("--no-pager");
        cmd.addAll(args);

        // 工作目录固定为工作区：这样 `add -A` 的 pathspec 默认范围就是工作区根，
        // 同时因为显式给了 --git-dir，git 不会去向上嗅探工作区/父目录里用户自己的 .git
        ProcessBuilder pb =
                new ProcessBuilder(cmd).directory(workspace.toFile()).redirectErrorStream(true);
        // 子进程环境走白名单：git 不需要宿主密钥，且要避免它读到无关凭据
        EnvGuard.whitelist(pb, harnessProperties == null ? List.of() : harnessProperties.getCommandEnvAllowKeys());
        // 固定提交身份与 locale：不依赖用户的 git 全局配置，也避免中文环境下输出格式漂移
        Map<String, String> env = pb.environment();
        env.put("GIT_AUTHOR_NAME", authorName());
        env.put("GIT_AUTHOR_EMAIL", authorEmail());
        env.put("GIT_COMMITTER_NAME", authorName());
        env.put("GIT_COMMITTER_EMAIL", authorEmail());
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("LC_ALL", "C.UTF-8");
        env.put("LANG", "C.UTF-8");
        int timeout = props.getTimeoutSeconds() > 0 ? props.getTimeoutSeconds() : 30;
        return exec(pb, timeout);
    }

    /**
     * 执行子进程并按超时收敛：先起读取线程把输出读干净，再 {@code waitFor(超时)}，最后取回全部输出。
     *
     * <p>为什么必须并发读：git 的输出量虽小，但一旦写满管道缓冲区就会与父进程互相等死
     * （父进程等它退出、它等父进程读管道），表现为「git 卡住直到超时」。
     */
    private GitResult exec(ProcessBuilder pb, int timeoutSeconds) {
        Process process = null;
        try {
            process = pb.start();
            Drain drain = new Drain(process);
            drain.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                BackgroundProcessManager.killTree(process.pid());
                process.destroyForcibly();
                return new GitResult(false, "git 执行超时（>" + timeoutSeconds + "s），已终止");
            }
            drain.join(2000);
            return new GitResult(process.exitValue() == 0, drain.text());
        } catch (IOException e) {
            return new GitResult(false, "执行 git 失败: " + e.getMessage() + "（请确认已安装 git）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new GitResult(false, "git 命令被中断");
        }
    }

    /** 守护读线程：把子进程输出（stdout 与 stderr 合并）收进缓冲区。 */
    private static final class Drain extends Thread {

        private final Process process;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        Drain(Process process) {
            super("vc-drain-" + process.pid());
            this.process = process;
            setDaemon(true);
        }

        @Override
        public void run() {
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    synchronized (buffer) {
                        buffer.write(buf, 0, n);
                    }
                }
            } catch (IOException ignored) {
                // 进程被终止导致的流关闭属正常收尾
            }
        }

        String text() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }
    }

    private String gitExecutable() {
        return StringUtils.hasText(props.getGitExecutable())
                ? props.getGitExecutable().trim()
                : "git";
    }

    private String authorName() {
        return StringUtils.hasText(props.getAuthorName())
                ? props.getAuthorName().trim()
                : "DeepSeek Harness";
    }

    private String authorEmail() {
        return StringUtils.hasText(props.getAuthorEmail())
                ? props.getAuthorEmail().trim()
                : "harness@localhost";
    }

    /**
     * git 是否可用（带缓存）。
     *
     * <p>首次调用执行一次 {@code git --version}：没装 git 时前端据此给出「请先安装 git」的提示，
     * 而不是让用户对着一个永远空白的列表猜原因。结果缓存，避免每个请求都拉起一个进程。
     */
    public boolean gitAvailable() {
        Boolean cached = gitAvailable.get();
        if (cached != null) {
            return cached;
        }
        boolean available;
        try {
            ProcessBuilder pb = new ProcessBuilder(gitExecutable(), "--version");
            pb.redirectErrorStream(true);
            EnvGuard.whitelist(pb, List.of());
            GitResult result = exec(pb, 5);
            available = result.ok() && result.text().toLowerCase(Locale.ROOT).contains("git version");
        } catch (Exception e) {
            available = false;
            log.info("未检测到可用的 git（版本管理将不可用）: {}", brief(e));
        }
        if (!available) {
            log.warn(
                    "[版本管理] 未检测到 git，可执行文件: {}。安装 git 后重启服务即可自动启用对话快照；"
                            + "也可用 harness.version-control.git-executable 指定绝对路径。",
                    gitExecutable());
        }
        gitAvailable.set(available);
        return available;
    }

    /** 解析 {@code git show --numstat -z} 输出：路径 → {增, 删}（二进制为 {-1,-1}）。 */
    private Map<String, int[]> parseNumstat(String raw) {
        Map<String, int[]> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String line : raw.split("\u0000")) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.trim().split("\t");
            if (parts.length < 3) {
                continue;
            }
            try {
                int add = "-".equals(parts[0]) ? -1 : Integer.parseInt(parts[0]);
                int del = "-".equals(parts[1]) ? -1 : Integer.parseInt(parts[1]);
                // 重命名时 numstat 的路径段可能是 `old => new`，两种写法都收进来
                out.put(parts[2], new int[] {add, del});
            } catch (NumberFormatException ignored) {
                // 非数字行（如对象名）跳过
            }
        }
        return out;
    }

    /** 把 git 的 status 字母归一成前端好用的 A/M/D/R/C。 */
    private String normalizeStatus(String status) {
        if (status == null || status.isEmpty()) {
            return "M";
        }
        char c = Character.toUpperCase(status.charAt(0));
        return switch (c) {
            case 'A' -> "A";
            case 'D' -> "D";
            case 'R' -> "R";
            case 'C' -> "C";
            default -> "M";
        };
    }

    /** 从提交正文里取尾注值（如 {@code Session-Id: 12}）。 */
    private String trailerValue(String body, String key) {
        if (body == null || body.isBlank()) {
            return null;
        }
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(key)) {
                String value = trimmed.substring(key.length()).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /**
     * 从提交正文里取整数尾注（如 {@code Files: 3}）；缺失或非法时返回 null。
     *
     * <p>返回 null 而不是 0：0 会被前端当作「本轮没有文件变更」而不给任何提示，
     * 与「这条旧快照没记录文件数、需要另查」是两件事。
     */
    private Integer intTrailer(String body, String key) {
        String value = trailerValue(body, key);
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 从提交正文里取长整数尾注（如 {@code Message-Id: 1234}）；缺失或非法时返回 null。 */
    private Long longTrailer(String body, String key) {
        String value = trailerValue(body, key);
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** epoch 秒 → yyyy-MM-dd HH:mm:ss（与全局 Jackson 时间格式一致）。 */
    private String formatTime(String epochSeconds) {
        try {
            long seconds = Long.parseLong(epochSeconds);
            return LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds), ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (NumberFormatException e) {
            return epochSeconds;
        }
    }

    /** 粗略的二进制判定：出现 NUL 字节即视为二进制（与 FileService 的判定口径一致）。 */
    private boolean looksBinary(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int probe = Math.min(text.length(), 8000);
        for (int i = 0; i < probe; i++) {
            if (text.charAt(i) == '\0') {
                return true;
            }
        }
        return false;
    }

    private String truncate(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "\n…（内容过长，已截断，仅展示前 " + limit + " 字符）";
    }

    // ===================================================================
    // 五、入参与路径校验
    // ===================================================================

    /** 工作区目录：必须是已存在的目录，否则返回 null（查询类接口按「没有数据」处理，不抛异常）。 */
    private Path requireWorkspaceQuietly(String workspacePath) {
        if (!StringUtils.hasText(workspacePath)) {
            return null;
        }
        try {
            Path path = Path.of(workspacePath.trim()).toAbsolutePath().normalize();
            return Files.isDirectory(path) ? path : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 提交哈希校验：只允许十六进制（4~64 位）。
     *
     * <p>否则一个带 {@code --output=/etc/passwd} 之类内容的「哈希」会被当成 git 参数执行。
     */
    private String requireHash(String hash) {
        if (!StringUtils.hasText(hash)) {
            throw new BizException(400, "缺少快照标识");
        }
        String value = hash.trim();
        if (!value.matches("[0-9a-fA-F]{4,64}")) {
            throw new BizException(400, "非法的快照标识: " + hash);
        }
        return value;
    }

    /**
     * 文件相对路径校验：拒绝绝对路径与任何 {@code ..} 段。
     *
     * <p>相对路径会被拼进 {@code git show <hash>:<path>}，因此必须挡住越界写法。
     */
    private String requireRelativePath(String path) {
        if (!StringUtils.hasText(path)) {
            throw new BizException(400, "缺少文件路径");
        }
        String value = path.trim().replace('\\', '/');
        if (value.startsWith("/") || value.matches("^[A-Za-z]:.*")) {
            throw new BizException(400, "文件路径必须是相对工作区的路径: " + path);
        }
        for (String segment : value.split("/")) {
            if ("..".equals(segment)) {
                throw new BizException(400, "文件路径不允许包含 .. : " + path);
            }
        }
        return value;
    }

    /**
     * 对比基线校验：允许空（= 父提交）、{@link #WORKTREE} 或十六进制哈希。
     *
     * <p>与 {@link #requireHash} 一样必须白名单校验：这个值会被拼进 {@code git diff} 参数，
     * 放任传入 {@code --output=/etc/passwd} 之类的内容就是命令注入面。
     */
    private String requireBase(String base) {
        if (!StringUtils.hasText(base)) {
            return null;
        }
        String value = base.trim();
        if (WORKTREE.equalsIgnoreCase(value)) {
            return WORKTREE;
        }
        if (!value.matches("[0-9a-fA-F]{4,64}")) {
            throw new BizException(400, "非法的对比基线: " + base);
        }
        return value;
    }

    /** 异常信息摘要：日志里只需要一句原因，不打全堆栈（版本管理失败属可预期旁路故障）。 */
    private String brief(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
