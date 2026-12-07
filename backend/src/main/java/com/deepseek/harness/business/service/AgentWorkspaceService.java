package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Agent 会话的工作目录管理：一个会话一个目录，名字就是会话 uuid。
 *
 * <pre>
 * <pre>
 * <pre>
 *   {会话工作区}/                       ← 用户自己的项目目录（或临时目录）
 *     ├── agent_workspaces/             ← 本应用在这里放所有 Agent 的目录
 *     │     ├── agent-{id}/             ← 某个 Agent 的主目录 = 它的「知识库」
 *     │     │     ├── README.md          ← 自动生成
 *     │     │     ├── 规范.md / 脚本 …   ← 作者放的知识文件
 *     │     │     ├── {会话uuid-1}/      ← 该 Agent 的会话沙箱
 *     │     │     └── {会话uuid-2}/
 *     │     └── agent-{id2}/
 *     └── （用户自己的项目文件）
 *
 *   手工新建的 Agent（没有来源会话）没有工作区，落到全局：
 *   {dataDir}/agent_workspaces/agent-{id}/
 * </pre>
 *
 * <h2>为什么 Agent 目录放在来源会话的工作区里</h2>
 *
 * <p>用户的真实路径是「在一个项目会话里做出东西 → 转成 Agent」，因此那个会话的工作区
 * 就是这个 Agent 的「来处」。把主目录放在 {@code {工作区}/agent_workspaces/agent-{id}}：
 *
 * <ul>
 *   <li>「会话产物 → 知识库」在同一个树里，复制是本地的、零跨盘风险；</li>
 *   <li>用户在自己的项目目录下就能看到 Agent 的文件夹，直观；</li>
 *   <li>只有<b>一层</b> wrapper（{@code agent_workspaces}）+ <b>一层</b> agent 目录，
 *       不再套「工作区/agent_workspaces/agent-N/workspace/…」这种多层结构。</li>
 * </ul>
 *
 * <h2>为什么主目录路径要落库</h2>
 *
 * <p>主目录位置依赖「源会话的工作区」，而工作区会变（源会话可能被彻底删除）。
 * 把最终路径写进 {@code agent.workspace_dir}，之后一律以它为准——
 * 否则会出现「Agent 还在，但知识库凭空找不到了」。
 *
 * <h2>为什么要按 Agent 分主目录</h2>
 *
 * <p>上一版把所有会话目录平铺在父目录下，结果每个 Agent 都「没有自己的东西」：
 * 会话里模型不知道这个 Agent 是干什么的、有什么可用的知识或脚本，
 * 只能靠 {@code systemPrompt} 里那几句话——这样的 Agent 与「换了个提示词的普通对话」
 * 没有区别，也就是「效果很鸡肋」的来源。
 *
 * <p>现在每个 Agent 有自己的主目录，作者可以往里放说明、知识文件、脚本模板；
 * 每次开新会话时把这些内容<b>注入提示词</b>（见 {@link #describeAgentDir}），
 * 模型开场就知道自己的职责与手头有什么。
 *
 * <h2>为什么工具根目录仍是「会话子目录」而不是主目录</h2>
 *
 * <p>同一个 Agent 可能被发布给多个使用者。若工具根目录是共享的主目录，
 * A 的会话就能读到 B 会话产出的文件——那是跨用户数据泄漏。
 * 因此：主目录的内容以<b>文本形式注入</b>（只读、可控、可截断），
 * 会话目录才是工具的可写沙箱。这样「能知道 Agent 是什么」与「会话之间互不可见」两者兼得。
 *
 * <h2>与 {@code TempSessionService} 的关系</h2>
 *
 * <p>逻辑几乎相同（同样的 UUID 目录名、同样的删除判据、同样的越界双保险），
 * <b>刻意复制而不是抽公共基类</b>，理由有两条：
 *
 * <ol>
 *   <li>两者的<b>语义与风险不同</b>：临时目录是「可弃的草稿」，删错只是丢草稿；
 *       Agent 目录里可能是用户要留的成果，删错代价高得多。将来若要给 Agent 目录加
 *       额外保护（比如「有文件时拒绝自动清理」），改动不该牵连临时会话。</li>
 *   <li>抽基类就得把「父目录怎么算」「删不删」做成可覆盖的钩子，读代码的人要跨两个类
 *       才能确认「这个删除到底会不会递归」。这类安全相关代码，<b>一眼看懂比消除重复更重要</b>。</li>
 * </ol>
 *
 * <p>安全要点（与 {@code TempSessionService} 同一把尺子，不要放松）：
 * 目录名只由后端生成的 UUID 拼接，<b>不接受任何外部输入</b>；删除时同样只认 UUID 形态的目录名
 * ——只做 {@code startsWith(parent)} 的话，一个名为 {@code ..} 的目录名会被规范化成父目录的上级，
 * 仍然以 parent 开头、校验通过，随后被递归删除。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentWorkspaceService {

    /** 默认父目录名（位于数据目录之下）。 */
    private static final String DEFAULT_DIR_NAME = "agent_workspaces";

    /** 数据目录未配置时的兜底根目录（与 TempSessionService / CryptoService 保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    /** 知识库清单最多列多少个文件（防止几百个文件把上下文撑爆）。 */
    private static final int MAX_LISTED = 40;

    /** 知识库正文注入的**总**字符预算（所有文件加起来，超出后逐个截断）。 */
    private static final int MAX_KNOWLEDGE_CHARS = 6000;

    /** 单个知识文件的体积上限：超过就不读正文（多半是日志/数据文件，没有注入价值）。 */
    private static final long MAX_SINGLE_FILE_BYTES = 256 * 1024;

    /** 会话 uuid 的严格形态（与 TempSessionService 完全相同，两处必须一致）。 */
    private static final java.util.regex.Pattern UUID_LIKE = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final HarnessProperties props;

    /**
     * Agent 会话的父目录（绝对路径，不保证已存在）。
     *
     * <p>优先取 {@code harness.agent-session-dir}；未配置时落到数据目录下的
     * {@code agent_workspaces}。
     */
    public Path parentDir() {
        String configured = props.getAgentSessionDir();
        Path base;
        if (StringUtils.hasText(configured)) {
            base = Path.of(configured.trim());
        } else {
            String dataDir = props.getDataDir();
            Path root = StringUtils.hasText(dataDir)
                    ? Path.of(dataDir.trim())
                    : Path.of(System.getProperty("user.home"), DEFAULT_DATA_DIR);
            base = root.resolve(DEFAULT_DIR_NAME);
        }
        return base.toAbsolutePath().normalize();
    }

    /**
     * 某个 Agent 的主目录（按全局约定推导，绝对路径，不保证已存在）。
     *
     * <p>目录为 {@code {父目录}/agent-{id}}。带前缀是为了与「会话 uuid 目录」在视觉上区分开。
     *
     * <p><b>注意</b>：从会话转出的 Agent 主目录放在来源会话的工作区下（见 {@link #agentDirIn}），
     * 那条路径已经落库到 {@code agent.workspace_dir}。因此调用方应优先用
     * {@link #resolveAgentDir}，它会先看落库值，再退回这里。
     */
    public Path agentDir(Long agentId) {
        if (agentId == null || agentId <= 0) {
            throw new BizException(400, "缺少有效的 Agent id，无法定位主目录");
        }
        return agentDirIn(parentDir(), agentId);
    }

    /**
     * 在指定父目录下推导 Agent 主目录（{@code parent/agent-{id}}）。
     *
     * <p>为什么需要显式传 parent：从会话转出的 Agent 要落在
     * <b>该会话工作区下的 agent_workspaces/</b>，而不是全局目录。
     * 这样「会话产物 → Agent 知识库」就在同一棵树里，复制天然成立。
     */
    public Path agentDirIn(Path parent, Long agentId) {
        if (agentId == null || agentId <= 0) {
            throw new BizException(400, "缺少有效的 Agent id，无法定位主目录");
        }
        Path base = parent.toAbsolutePath().normalize();
        Path target = base.resolve("agent-" + agentId).normalize();
        // 双保险：不允许落点逃出给定父目录
        if (!target.startsWith(base) || target.equals(base)) {
            throw new BizException(400, "Agent 主目录越界，已拒绝");
        }
        return target;
    }

    /**
     * 解析一个 Agent 实际的主目录：先看落库的 {@code workspaceDir}，没有再退回全局约定。
     *
     * <p>为什么以落库值为准：从会话转出的 Agent 主目录位于「源会话工作区」之下，
     * 而源会话可能被彻底删除——那时已无法反查它原来指向哪个目录。
     * 把路径存下来，Agent 的家就固定了，不受源会话后续变化影响。
     *
     * @param agentId Agent id
     * @param workspaceDir 落库的主目录路径（可为 null）
     */
    public Path resolveAgentDir(Long agentId, String workspaceDir) {
        if (StringUtils.hasText(workspaceDir)) {
            try {
                return Path.of(workspaceDir.trim()).toAbsolutePath().normalize();
            } catch (Exception e) {
                log.warn("Agent {} 的 workspaceDir 无法解析（{}），退回全局约定", agentId, workspaceDir);
            }
        }
        return agentDir(agentId);
    }

    /**
     * 会话工作区下用于放 Agent 的目录名。
     *
     * <p>放在会话工作区里的 {@code agent_workspaces/} 之下，而不是直接摊在工作区根：
     * 用户的工作区往往是自己项目的根目录，直接往里塞 {@code agent-1} 会污染项目结构、
     * 也可能被他自己项目的构建/提交带走。
     */
    public static final String WORKSPACE_AGENT_SUBDIR = "agent_workspaces";

    /**
     * 推导「从某个会话转出的 Agent」应放在哪个主目录：
     * {@code {会话工作区}/agent_workspaces/agent-{id}}。
     *
     * <p>与 {@link #agentDir} 的区别只是父目录不同——这里用会话工作区，
     * 因此源会话的产物和 Agent 知识库在同一个树里，复制是本地的、语义直观。
     *
     * @param sessionWorkspacePath 来源会话的工作区绝对路径（可为空）
     * @param agentId Agent id
     * @return 主目录；sessionWorkspacePath 为空时退回全局约定
     */
    public Path agentDirUnderSession(String sessionWorkspacePath, Long agentId) {
        if (!StringUtils.hasText(sessionWorkspacePath)) {
            return agentDir(agentId);
        }
        try {
            Path ws = Path.of(sessionWorkspacePath.trim()).toAbsolutePath().normalize();
            return agentDirIn(ws.resolve(WORKSPACE_AGENT_SUBDIR), agentId);
        } catch (Exception e) {
            log.warn("按会话工作区推导 Agent {} 主目录失败（{}），退回全局约定", agentId, e.getMessage());
            return agentDir(agentId);
        }
    }

    /**
     * 确保 Agent 主目录存在，并在**首次创建**时放一份 README 说明。
     *
     * <p>为什么自动写 README：绝大多数人不会主动去翻文件系统。给一份默认说明，
     * 作者就知道「往这里放文件，Agent 每次开场都会读到」，而不是建完一个空目录不知所措。
     * 已经有同名文件时绝不覆盖——那可能是作者自己写的。
     *
     * @return 主目录路径
     */
    public Path ensureAgentDir(Long agentId, String agentName) {
        return ensureAgentDir(agentDir(agentId), agentId, agentName);
    }

    /**
     * 在指定目录上初始化知识库（含 README）。
     *
     * <p>与 {@link #ensureAgentDir(Long, String)} 的差别只有「目录在哪」：
     * 从会话转出的 Agent 落在会话工作区之下，因此必须由调用方把目标目录算好传进来。
     */
    public Path ensureAgentDir(Path dir, Long agentId, String agentName) {
        try {
            Files.createDirectories(dir);
            Path readme = dir.resolve("README.md");
            if (!Files.exists(readme)) {
                String title = agentName == null || agentName.isBlank() ? "Agent " + agentId : agentName.trim();
                String text = "# " + title + "\n\n"
                        + "这个目录是本 Agent 的**知识库**。每次开启新会话时，这里的内容会被读取并注入给模型，\n"
                        + "因此在这里放的文件相当于「这个 Agent 的长期记忆与工具手册」。\n\n"
                        + "## 放什么\n\n"
                        + "- 业务背景、术语表、判断标准（让模型知道「这个 Agent 是干什么的」）\n"
                        + "- 固定的模板、话术、检查清单\n"
                        + "- 需要反复使用的脚本（模型可以照抄到自己的会话目录里执行）\n\n"
                        + "## 注意\n\n"
                        + "- 这里的内容对所有被授权的使用者可见，**不要放口令、密钥等敏感信息**；\n"
                        + "- 各会话的产出写在各自的会话目录（`{会话uuid}/`）里，不会混到这里；\n"
                        + "- 单个文件与整目录注入都有体积上限，太大的文件会被截断。\n";
                Files.writeString(readme, text, java.nio.charset.StandardCharsets.UTF_8);
                log.info("已为 Agent {} 初始化主目录与 README: {}", agentId, dir);
            }
        } catch (IOException e) {
            // 主目录建不出来不该让会话开不起来：注入环节会退化成「无知识库」，
            // 对话本身仍然可用（与技能注入失败时的容错方向一致）
            log.warn("初始化 Agent {} 主目录失败({}): {}", agentId, dir, e.getMessage());
        }
        return dir;
    }

    /**
     * 生成「Agent 知识库」的文本描述，供注入提示词。
     *
     * <p>注入而不是让工具去读，是为了守住跨用户隔离：同一 Agent 可能发布给多个人，
     * 若工具根目录设为共享主目录，A 就能读到 B 会话的文件。这里只把
     * <b>主目录</b>的文件清单与说明文本交给模型，会话产出仍在各自的沙箱里。
     *
     * <p>体积控制：只列一层深度、最多 {@link #MAX_LISTED} 个条目；
     * README 截断到 {@link #MAX_README_CHARS}。原因是这段内容每轮对话都会进上下文，
     * 放任它增长等于持续烧 token，而目录里放几百个文件的情况并不罕见。
     *
     * @return 描述文本；主目录不存在或无内容时返回空串（调用方据此跳过注入）
     */
    public String describeAgentDir(Long agentId) {
        try {
            return describeAgentDir(agentDir(agentId), agentId);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 生成知识库描述（按给定目录）。
     *
     * <p>需要这个重载是因为主目录位置不再固定：从会话转出的 Agent 放在会话工作区下，
     * 其路径落库在 {@code agent.workspace_dir}，调用方必须把真实路径传进来。
     */
    public String describeAgentDir(Path dir, Long agentId) {
        if (agentId == null) {
            return "";
        }
        if (!Files.isDirectory(dir)) {
            return "";
        }
        List<String> files = new ArrayList<>();
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(p -> !Files.isDirectory(p))
                    // 会话子目录不列：它们属于各个会话，与本 Agent 的知识无关
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .limit(MAX_LISTED)
                    .forEach(p -> {
                        try {
                            files.add("- " + p.getFileName() + "（" + Files.size(p) + " 字节）");
                        } catch (IOException e) {
                            files.add("- " + p.getFileName());
                        }
                    });
        } catch (IOException e) {
            log.warn("读取 Agent {} 主目录失败: {}", agentId, e.getMessage());
        }
        if (files.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("## 本 Agent 的知识库\n\n");
        sb.append("工作目录下的 `agent-").append(agentId).append("/` 是这个 Agent 的知识库，其中的文件是它的长期设定与工具手册。可用文件：\n\n");
        files.forEach(f -> sb.append(f).append('\n'));

        // 逐个注入**文本文件正文**，而不是只列文件名。
        //
        // 这一条是「知识库到底有没有用」的分水岭：只给清单的话，作者往目录里放了
        // 《纪要格式规范.md》，模型只知道「有这么个文件」却看不到内容，
        // 于是它既不会遵守规范、也不知道该怎么读（会话的工作目录是子目录，
        // 父目录不在工具沙箱内）——知识库就完全形同虚设。
        //
        // 体积上限：总量控制在 MAX_KNOWLEDGE_CHARS 之内，逐个文件按剩余预算截断。
        // 这段内容每轮对话都会进上下文，放任增长等于持续烧 token。
        int budget = MAX_KNOWLEDGE_CHARS;
        for (Path file : collectKnowledgeFiles(dir)) {
            if (budget <= 0) {
                sb.append("\n…（知识库内容较多，以上为截断后的部分）\n");
                break;
            }
            String name = file.getFileName().toString();
            String text = readTextQuietly(file);
            if (text == null || text.isBlank()) {
                // 二进制文件或读不出来：跳过正文，文件名已经在清单里列过了
                continue;
            }
            String trimmed = text.trim();
            if (trimmed.length() > budget) {
                trimmed = trimmed.substring(0, budget) + "\n…（已截断）";
            }
            budget -= trimmed.length();
            sb.append("\n### ").append(name).append("\n\n").append(trimmed).append('\n');
        }
        return sb.toString();
    }

    /**
     * 收集主目录下可作为「知识」的文本文档（不递归、不含子目录）。
     *
     * <p>只取一层：主目录是作者手工维护的知识库，往里套多层目录会让注入内容的
     * 来源变得难以预期（哪一层优先？总量怎么算？）。需要组织复杂知识时，
     * 用一个 Markdown 文件写清楚即可。
     *
     * <p>排序 + 上限：顺序稳定才能让「同一份配置每次注入的内容一致」，
     * 否则模型每轮看到的知识顺序都在变，行为会飘。
     */
    private List<Path> collectKnowledgeFiles(Path dir) {
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .limit(MAX_LISTED)
                    .toList();
        } catch (IOException e) {
            log.warn("列出 Agent 知识库文件失败 {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    /**
     * 读文本文件；二进制或体积超限时返回 null（调用方跳过正文）。
     *
     * <p>为什么要判二进制：知识库里可能有人放 PDF / 图片，硬读成字符串会得到
     * 一堆乱码塞进上下文——既浪费 token 又干扰模型。
     * 判据用「是否含 NUL 字节」这个简单可靠的启发式。
     */
    private String readTextQuietly(Path file) {
        try {
            long size = Files.size(file);
            // 单文件上限比总量上限更严：一个 5MB 的日志文件没有注入价值
            if (size > MAX_SINGLE_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            for (byte b : bytes) {
                if (b == 0) {
                    return null; // 含 NUL：按二进制处理
                }
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("读取知识文件失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    /**
     * 为某个 Agent 的会话创建独立工作目录并返回其绝对路径。
     *
     * <p>落在 Agent 主目录之下（{@code agent-{id}/{会话uuid}}），
     * 这样「这个会话属于哪个 Agent」在文件系统上是一眼可见的。
     *
     * @param agentId Agent id
     * @param sessionUuid 后端生成的会话 uuid
     */
    public Path createSessionWorkDir(Long agentId, String sessionUuid) {
        return createSessionWorkDir(agentDir(agentId), agentId, sessionUuid);
    }

    /**
     * 在指定 Agent 主目录下创建会话工作目录。
     *
     * <p>同样的道理：主目录可能在会话工作区下，调用方要把算好的路径传进来。
     */
    public Path createSessionWorkDir(Path agentRoot, Long agentId, String sessionUuid) {
        String uuid = requireUuid(sessionUuid);
        Path target = agentRoot.resolve(uuid).normalize();
        if (!target.startsWith(agentRoot) || target.equals(agentRoot)) {
            throw new BizException(400, "Agent 会话目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new BizException(
                    500, "创建 Agent 会话目录失败(" + target + "): " + e.getMessage() + "；可在配置中指定 harness.agent-session-dir");
        }
        log.info("已为 Agent {} 的会话 {} 创建工作目录 {}", agentId, uuid, target);
        return target;
    }

    /**
     * 删除某个 Agent 会话的工作目录（连同其父级 Agent 目录**若已空**）。
     *
     * <p>只删会话子目录，再把「空的 Agent 主目录」顺手清掉——
     * 但主目录里还有知识库文件时绝不动它，那是作者的东西。
     */
    public void deleteSessionWorkDir(Long agentId, String sessionUuid) {
        if (agentId == null) {
            return;
        }
        deleteSessionWorkDir(agentDir(agentId), sessionUuid);
    }

    /** 同上，但主目录由调用方给出（可能在会话工作区下）。 */
    public void deleteSessionWorkDir(Path agentRoot, String sessionUuid) {
        if (!StringUtils.hasText(sessionUuid) || agentRoot == null) {
            return;
        }
        String uuid;
        try {
            uuid = requireUuid(sessionUuid);
        } catch (BizException e) {
            log.warn("拒绝对非 Agent 目录执行递归删除（目录名不是会话 UUID）: {}", sessionUuid);
            return;
        }
        Path target = agentRoot.resolve(uuid).normalize();
        if (!target.startsWith(agentRoot) || target.equals(agentRoot)) {
            log.warn("拒绝删除越界的 Agent 会话目录: {}", target);
            return;
        }
        deleteRecursively(target);
        // 会话目录清掉后若 Agent 主目录空了就一并删（避免留下大量空目录）；
        // 里面有 README/知识文件时保留——那是作者维护的内容。
        try (Stream<Path> rest = Files.list(agentRoot)) {
            if (rest.findAny().isEmpty()) {
                deleteRecursively(agentRoot);
            }
        } catch (IOException e) {
            /* 目录不存在或不可读：无需处理 */
        }
    }

    /**
     * 删除整个 Agent 主目录（含知识库与所有会话子目录）。
     *
     * <p>只在 Agent 记录本身被删除时调用：那时知识库已经没有归属，
     * 留着只会变成一堆看不懂的无主目录。日常删除单个<b>会话</b>不碰这里
     * （见 {@link #deleteSessionWorkDir}），作者的知识库要保留。
     *
     * <p>安全：目录名由 {@link #agentDir} 按 {@code agent-{id}} 生成，
     * 不接受任何外部输入；这里再校验一次它确实位于父目录之下。
     */
    public void deleteAgentDir(Long agentId) {
        deleteAgentDir(agentDir(agentId));
    }

    /**
     * 删除给定的 Agent 主目录。
     *
     * <p>安全校验与原来一致，只是把「路径从哪来」交给调用方：
     * 主语允许位于会话工作区下（从会话转出的 Agent），因此不能再要求它
     * 必须以全局 parentDir 为前缀——改为拒绝删除「过短/过浅」的路径（见下）。
     */
    public void deleteAgentDir(Path dir) {
        if (dir == null) {
            return;
        }
        Path target = dir.toAbsolutePath().normalize();
        // 安全底线：必须是一个 agent-* 目录，且自身有父目录。
        // 不能再用「必须以全局 parentDir 开头」——主目录现在可能在会话工作区下。
        // 改为按目录名形态判定：只有 {@code agent-{数字}} 这种由本服务生成的名字才允许删。
        Path name = target.getFileName();
        if (name == null || !name.toString().matches("agent-\\d+")) {
            log.warn("拒绝删除非 Agent 主目录形态的路径: {}", target);
            return;
        }
        if (target.getParent() == null) {
            log.warn("拒绝删除没有父目录的路径: {}", target);
            return;
        }
        deleteRecursively(target);
        log.info("已清理 Agent 主目录（含知识库）: {}", target);
    }

    /** 递归删除一个目录（不存在视为成功）。 */
    private void deleteRecursively(Path target) {
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(target)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除 Agent 目录文件失败 {}: {}", p, e.getMessage());
                }
            });
            log.info("已清理 Agent 目录 {}", target);
        } catch (IOException e) {
            log.warn("清理 Agent 目录失败 {}: {}", target, e.getMessage());
        }
    }

    /** 复制知识库时跳过的目录名（这些都是依赖/产物，注入与阅读价值极低）。 */
    private static final java.util.Set<String> COPY_SKIP_DIRS =
            java.util.Set.of(".git", "node_modules", "target", "dist", "build", ".idea", ".vscode", "__pycache__");

    /** 复制知识库时的单文件上限：太大的文件既不注入也不该塞进 Agent 目录。 */
    private static final long MAX_COPY_FILE_BYTES = 2L * 1024 * 1024;

    /** 复制知识库时的文件总数上限：防止一次把整个项目搬进 Agent 目录。 */
    private static final int MAX_COPY_FILES = 200;

    /**
     * 把一个会话的工作目录内容复制进 Agent 主目录（作为知识库的补充材料）。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>用户常常是「在一个会话里做出了有用的东西，然后把它转成 / 发布成 Agent」。
     * 那些产物（规范文档、模板、脚本）就躺在会话目录里，而会话目录是沙箱、
     * 后续新建的会话看不到它。把内容复制进主目录，这个 Agent 才算真的「带上了自己的资料」。
     *
     * <h2>为什么是复制而不是移动</h2>
     *
     * <p>移动会把原会话的产物搬空，用户回头看那个会话会发现文件没了。
     * 复制失败可以重来，移动失败会留下半截目录。
     *
     * <h2>安全与体积</h2>
     *
     * <ul>
     *   <li>源目录必须在 Agent 父目录之内（{@link #isAgentPath}）：绝不去读用户的项目目录；</li>
     *   <li>跳过 {@code .git/node_modules/target} 等目录：依赖与产物搬过来只会有噪音；</li>
     *   <li>单文件 2MB / 总数 200 个上限：防止一次把整个项目搬进 Agent 目录；</li>
     *   <li>同名文件<b>不覆盖</b>：主目录里可能已有作者自己的版本，那更权威。</li>
     * </ul>
     *
     * @param agentId Agent id
     * @param sourcePath 会话的工作目录（绝对路径）
     * @return 实际复制的文件数（0 表示没有可复制的文件或源目录不合法）
     */
    public int copySessionFilesToAgentDir(Long agentId, String sourcePath) {
        return copySessionFilesToAgentDir(agentDir(agentId), agentId, sourcePath);
    }

    /**
     * 把会话工作目录的内容复制进**指定的** Agent 主目录。
     *
     * <p>重载的原因同上：主目录可能在会话工作区下，调用方要把真实路径传进来。
     *
     * @param targetDir Agent 主目录（调用方已算好）
     */
    public int copySessionFilesToAgentDir(Path targetDir, Long agentId, String sourcePath) {
        if (targetDir == null || agentId == null || !StringUtils.hasText(sourcePath)) {
            return 0;
        }
        Path source;
        try {
            source = Path.of(sourcePath.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return 0;
        }
        if (!Files.isDirectory(source)) {
            return 0;
        }
        // 来源**允许**是用户的项目目录：这正是本功能的意义所在——
        // 用户在一个项目会话里做出了规范/模板/脚本，转成 Agent 时要把这些东西带上。
        //
        // 上一版这里要求 isAgentPath(sourcePath)，即只接受 Agent 父目录内的来源；
        // 而普通会话的工作目录是用户自己选的项目文件夹（如 D:/projects/x），
        // 永远不满足条件，于是每一次复制都被静默跳过、文件一个都没过去。
        //
        // 取而代之的是三条更精确的边界：
        //   1) 拒绝文件系统根目录与用户主目录本身（那是「整盘拷贝」的误配，不是意图）；
        //   2) 只读不写源目录（Files.copy 只读来源）；
        //   3) 目标只是 Agent 主目录，且有体积与数量上限、同名不覆盖。
        if (isTooBroadSource(source)) {
            log.warn("拒绝从过于宽泛的目录复制（疑似误配置）: {}", source);
            return 0;
        }
        Path targetAbs = targetDir.toAbsolutePath().normalize();
        // 只防「自己复制到自己」这一种情况。
        //
        // 不能用「源包含目标」来判：新布局下 Agent 主目录就位于会话工作区之内
        // （{工作区}/agent_workspaces/agent-N），而「源」恰恰就是那个工作区——
        // 于是 source.startsWith 关系天然成立。若沿用「包含即跳过」，复制会永远不发生。
        //
        // 真正需要避免的是：源 == 目标（把主目录复制进它自己，无限递归）。
        // 另外源位于目标之下（源的路径以目标为前缀）也要跳过——那是「把 Agent 目录当来源」的误配。
        if (source.equals(targetAbs) || source.startsWith(targetAbs)) {
            return 0;
        }
        try {
            Files.createDirectories(targetAbs);
        } catch (IOException e) {
            log.warn("创建 Agent {} 主目录失败: {}", agentId, e.getMessage());
            return 0;
        }

        int[] copied = {0};
        try (Stream<Path> walk = Files.walk(source, 4)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !hasSkippedSegment(source, p))
                    .sorted()
                    .forEach(p -> {
                        if (copied[0] >= MAX_COPY_FILES) {
                            return;
                        }
                        try {
                            long size = Files.size(p);
                            if (size <= 0 || size > MAX_COPY_FILE_BYTES) {
                                return;
                            }
                            Path rel = source.relativize(p);
                            Path dest = targetAbs.resolve(rel).normalize();
                            // 双保险：复制目标不能逃出主目录
                            if (!dest.startsWith(targetAbs)) {
                                return;
                            }
                            // 不覆盖：主目录里已有的可能是作者自己维护的版本
                            if (Files.exists(dest)) {
                                return;
                            }
                            if (dest.getParent() != null) {
                                Files.createDirectories(dest.getParent());
                            }
                            Files.copy(p, dest);
                            copied[0]++;
                        } catch (IOException e) {
                            log.warn("复制会话文件到 Agent {} 主目录失败 {}: {}", agentId, p, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            log.warn("遍历会话目录失败 {}: {}", source, e.getMessage());
        }
        if (copied[0] > 0) {
            log.info("已把 {} 个文件从会话目录复制到 Agent {} 的知识库", copied[0], agentId);
        }
        return copied[0];
    }

    /**
     * 判断来源是否「过于宽泛」，不该整目录复制进 Agent 知识库。
     *
     * <h2>这条检查在防什么</h2>
     *
     * <p>不是权限校验（调用方已经鉴权过），而是防「一次误操作搬空整盘」：
     * 某个会话的 workspacePath 要是被填成了 {@code C:\} 或 {@code ~}，
     * 照做会把整盘扫一遍、把凭据目录也复制进知识库。
     *
     * <h2>为什么必须放行「应用自己的数据目录」</h2>
     *
     * <p>本应用把临时会话放在 {@code ~/.deepseek-harness/temp_dir/...} 下——
     * 它确实位于家目录，第一段也确实是 {@code .deepseek-harness}（以点开头）。
     * 上一版用「家目录下第一段以 . 开头就拒绝」这条规则，于是把<b>应用自己的目录也拒了</b>，
     * 表现为每次转出 Agent 都刷一条「拒绝从过于宽泛的目录复制」的 WARN，文件一个都过不去。
     *
     * <p>现在改成三档判定（顺序很重要）：
     * <ol>
     *   <li><b>先放行</b>应用自己的数据目录（含 temp_dir 与 Agent 父目录）；</li>
     *   <li>再拒绝文件系统根；</li>
     *   <li>最后拒绝家目录本身、以及家目录下真正的系统/凭据隐藏目录
     *       （{@code .ssh}、{@code .aws}、{@code .config} 等）。</li>
     * </ol>
     */
    private boolean isTooBroadSource(Path source) {
        // ---- 1. 应用自己的目录：无条件放行 ----
        // 这些是本应用写入的位置，谈不上「误配」，而且正是最常见的复制来源
        // （临时会话就在 temp_dir 下）。
        if (isOwnDataPath(source)) {
            return false;
        }

        // ---- 2. 文件系统根 ----
        if (source.getParent() == null) {
            return true;
        }

        // ---- 3. 家目录本身与凭据类隐藏目录 ----
        Path home = null;
        try {
            String h = System.getProperty("user.home");
            if (StringUtils.hasText(h)) {
                home = Path.of(h).toAbsolutePath().normalize();
            }
        } catch (Exception e) {
            /* 取不到家目录就不做这条判断 */
        }
        if (home == null) {
            return false;
        }
        if (source.equals(home)) {
            return true;
        }
        if (!source.startsWith(home)) {
            return false;
        }
        Path rel = home.relativize(source);
        if (rel.getNameCount() == 0) {
            return true;
        }
        String first = rel.getName(0).toString();
        if (!first.startsWith(".")) {
            return false;
        }
        // 到这里是「家目录下的隐藏目录」。其中有些是本应用自己的（已在第 1 步放行），
        // 所以这里只剩两类：本应用的其它隐藏目录算安全，真正的系统凭据目录要拒。
        return !isOwnDataPath(source);
    }

    /**
     * 是否属于应用自己管理的路径（数据目录、Agent 父目录、临时会话目录）。
     *
     * <p>这三个位置都是本应用自己写入的，内容可控，复制到知识库不存在
     * 「误搬用户凭据」的风险；反过来，把它们拒掉会让最常见的场景失效
     * （临时会话的产物就在 temp_dir 下）。
     */
    private boolean isOwnDataPath(Path source) {
        Path abs;
        try {
            abs = source.toAbsolutePath().normalize();
        } catch (Exception e) {
            return false;
        }
        // Agent 父目录
        try {
            if (abs.startsWith(parentDir())) {
                return true;
            }
        } catch (Exception e) {
            /* ignore */
        }
        // 数据目录本身（默认 ~/.deepseek-harness）：temp_dir、uploads 等都在它下面
        try {
            String dataDir = props.getDataDir();
            Path root = StringUtils.hasText(dataDir)
                    ? Path.of(dataDir.trim())
                    : Path.of(System.getProperty("user.home"), DEFAULT_DATA_DIR);
            Path rootAbs = root.toAbsolutePath().normalize();
            if (abs.startsWith(rootAbs)) {
                return true;
            }
        } catch (Exception e) {
            /* ignore */
        }
        return false;
    }

    /** 路径中是否含有需要跳过的目录（如 node_modules）。 */
    private boolean hasSkippedSegment(Path root, Path file) {
        Path rel = root.relativize(file);
        for (Path seg : rel) {
            String name = seg.toString();
            if (COPY_SKIP_DIRS.contains(name)) {
                return true;
            }
            // Agent 目录自身：绝不能把自己的家搬进自己。
            // 主目录就在 会话工作区/agent_workspaces/agent-{id}，而复制时源正是那个工作区；
            // 不跳过会形成 agent_workspaces/agent_workspaces/agent-N 的自我嵌套
            // ——用户看到的就是「多包了好几层」。
            if (WORKSPACE_AGENT_SUBDIR.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把一段文本写入 Agent 主目录下的某个文件（已存在则覆盖）。
     *
     * <p>用于自动生成的 README：它是「我们生成的」，覆盖是合理的
     * （作者若手改过，下次再生成会被覆盖——这是刻意的，因为该文件由系统维护）。
     *
     * @return 是否写入成功
     */
    public boolean writeAgentFile(Long agentId, String fileName, String content) {
        return writeAgentFile(agentDir(agentId), agentId, fileName, content);
    }

    /** 同上，但写入调用方指定的主目录（可能在会话工作区下）。 */
    public boolean writeAgentFile(Path dir, Long agentId, String fileName, String content) {
        if (dir == null || agentId == null || !StringUtils.hasText(fileName) || content == null) {
            return false;
        }
        // 文件名不接受路径分隔符：这是「往主目录写一个文件」，不是「任意路径写文件」
        String name = fileName.trim();
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            log.warn("拒绝写入非法文件名: {}", fileName);
            return false;
        }
        try {
            Path target = dir.toAbsolutePath().normalize();
            Files.createDirectories(target);
            Files.writeString(target.resolve(name), content, java.nio.charset.StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            log.warn("写入 Agent {} 的 {} 失败: {}", agentId, fileName, e.getMessage());
            return false;
        }
    }

    /**
     * 为 Agent 会话创建独立工作目录并返回其绝对路径。
     *
     * @param sessionUuid 后端生成的会话 uuid（唯一入参，且必须是合法 UUID）
     * @return 新建目录的绝对路径
     */
    public Path createWorkDir(String sessionUuid) {
        String uuid = requireUuid(sessionUuid);
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        // 双保险：即便 uuid 校验被将来改坏，也不允许落点逃出父目录
        if (!target.startsWith(parent) || target.equals(parent)) {
            throw new BizException(400, "Agent 会话目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new BizException(
                    500, "创建 Agent 会话目录失败(" + target + "): " + e.getMessage() + "；可在配置中指定 harness.agent-session-dir");
        }
        log.info("已为 Agent 会话 {} 创建工作目录 {}", uuid, target);
        return target;
    }

    /**
     * 判断某个路径是否位于 Agent 会话父目录之内。
     *
     * <p>删除会话时据此决定「能不能连目录一起清理」：只有本服务创建的目录才碰，
     * 用户自己的项目目录绝不能被连带删除。
     */
    public boolean isAgentPath(String path) {
        if (!StringUtils.hasText(path)) {
            return false;
        }
        try {
            Path candidate = Path.of(path.trim()).toAbsolutePath().normalize();
            return candidate.startsWith(parentDir());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 递归删除会话工作目录（目录不存在视为成功）。
     *
     * <p><b>目录名必须是合法 UUID</b>：见类注释里关于 {@code ..} 的说明。
     * 非 UUID 形态一律不碰（fail-closed）——宁可留下一个无用目录，也不能递归删错东西。
     */
    public void deleteWorkDir(String sessionUuid) {
        if (!StringUtils.hasText(sessionUuid)) {
            return;
        }
        String uuid;
        try {
            uuid = requireUuid(sessionUuid);
        } catch (BizException e) {
            log.warn("拒绝对非 Agent 目录执行递归删除（目录名不是会话 UUID）: {}", sessionUuid);
            return;
        }
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        if (!target.startsWith(parent) || target.equals(parent)) {
            log.warn("拒绝删除越界的 Agent 会话目录: {}", target);
            return;
        }
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(target)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除 Agent 会话文件失败 {}: {}", p, e.getMessage());
                }
            });
            log.info("已清理 Agent 会话目录 {}", target);
        } catch (IOException e) {
            log.warn("清理 Agent 会话目录失败 {}: {}", target, e.getMessage());
        }
    }

    /** 校验会话 uuid：只接受 UUID 形态，避免任何形式的路径拼接注入。 */
    private String requireUuid(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少会话标识，无法创建 Agent 目录");
        }
        String uuid = value.trim();
        if (!UUID_LIKE.matcher(uuid).matches()) {
            throw new BizException(400, "会话标识格式非法，拒绝用于目录名");
        }
        return uuid;
    }
}
