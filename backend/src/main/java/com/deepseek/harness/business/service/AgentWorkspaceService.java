package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Agent 的两类目录：**知识库**与**会话沙箱**。
 *
 * <pre>
 *   {dataDir}/agent_workspaces/                  ← 唯一根（harness.agent-session-dir 可覆盖）
 *     ├── agent-1/                               ← Agent 1 的知识库
 *     │     ├── README.md                        自动生成
 *     │     └── 规范.md / 脚本.sh …              作者放的知识文件
 *     ├── agent-2/
 *     └── _sessions/                             ← 所有会话沙箱，与 agent-* 平级
 *           ├── {会话uuid-1}/                    开新会话时：复制该 Agent 的知识库到这里
 *           └── {会话uuid-2}/
 * </pre>
 *
 * <h2>为什么知识库与会话沙箱必须分开</h2>
 *
 * <p>两者的读写语义完全不同：
 *
 * <table>
 *   <tr><th></th><th>知识库</th><th>会话沙箱</th></tr>
 *   <tr><td>谁写</td><td>作者（人工/自动补全）</td><td>模型（工具）</td></tr>
 *   <tr><td>谁读</td><td>所有会话共享</td><td>仅本会话</td></tr>
 *   <tr><td>生命周期</td><td>跟着 Agent</td><td>跟着会话</td></tr>
 * </table>
 *
 * <p>上一版把会话沙箱塞进知识库目录里（{@code agent-1/{uuid}}），带来三个连锁问题：
 * <ol>
 *   <li><b>路径规则不止一条</b>：知识库在全局、会话在 Agent 下、而转出时又想放到用户工作区
 *       —— 同一个目录被两套规则算出两个位置，于是磁盘上真的出现了两份；</li>
 *   <li><b>注入读的和工具写的不是同一处</b>：注入按落库路径读，复制按 id 推导写，
 *       结果「知识库有脚本但 Agent 用不到」；</li>
 *   <li>删除一个会话时还要小心别把知识库带走，判定逻辑一路加补丁。</li>
 * </ol>
 *
 * <p>分开之后：知识库路径<b>只由 agentId 决定</b>，会话沙箱路径<b>只由 sessionUuid 决定</b>，
 * 两者都是「一个入参、一条规则、没有任何重载」。不存在算错的可能。
 *
 * <h2>脚本怎么才能被执行</h2>
 *
 * <p>知识库是跨会话共享的只读素材，而工具（run_command 等）只能在自己会话的沙箱里动作
 * ——若两者不交汇，模型看得到脚本内容却执行不了。因此<b>开新会话时把知识库文件复制进沙箱</b>：
 * 模型既能读到，也能直接跑。这也是「主会话的产物要复制过去」这条需求的落点：
 * 转出 Agent 时把源会话产物复制进知识库，开新会话时再随知识库一起进沙箱。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentWorkspaceService {

    /** 默认根目录名（位于数据目录之下）。 */
    private static final String DEFAULT_DIR_NAME = "agent_workspaces";

    /** 数据目录未配置时的兜底根目录（与 TempSessionService / CryptoService 保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    /** 所有会话沙箱的父目录名，与 {@code agent-*} 平级。 */
    private static final String SESSIONS_DIR = "_sessions";

    /** 知识库清单最多列多少个文件（防止几百个文件把上下文撑爆）。 */
    private static final int MAX_LISTED = 40;

    /** 知识库正文注入的总字符预算。 */
    private static final int MAX_KNOWLEDGE_CHARS = 6000;

    /** 单个知识文件的体积上限：超过就不读正文。 */
    private static final long MAX_SINGLE_FILE_BYTES = 256 * 1024;

    /** 复制知识库进沙箱时的单文件上限。 */
    private static final long MAX_COPY_FILE_BYTES = 2L * 1024 * 1024;

    /** 复制时的文件总数上限。 */
    private static final int MAX_COPY_FILES = 200;

    /** 复制时跳过的目录（依赖与产物，没有执行价值且体积大）。 */
    private static final Set<String> COPY_SKIP_DIRS =
            Set.of(".git", "node_modules", "target", "dist", "build", ".idea", ".vscode", "__pycache__");

    /** 会话 uuid 的严格形态（与 TempSessionService 完全相同，两处必须一致）。 */
    private static final Pattern UUID_LIKE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final HarnessProperties props;

    // ==================================================================
    // 根目录
    // ==================================================================

    /**
     * Agent 目录的根（绝对路径，不保证已存在）。
     *
     * <p>优先取 {@code harness.agent-session-dir}；未配置时落到
     * {@code {dataDir}/agent_workspaces}。
     */
    public Path rootDir() {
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
     * 应用自己的数据根目录（用于判断「某个路径是不是本应用的」）。
     */
    private Path dataRoot() {
        String dataDir = props.getDataDir();
        return (StringUtils.hasText(dataDir)
                        ? Path.of(dataDir.trim())
                        : Path.of(System.getProperty("user.home"), DEFAULT_DATA_DIR))
                .toAbsolutePath()
                .normalize();
    }

    // ==================================================================
    // 知识库（每个 Agent 一个，路径只由 agentId 决定）
    // ==================================================================

    /**
     * 某个 Agent 的知识库目录：{@code {root}/agent-{id}}。
     *
     * <p><b>只有这一条规则</b>：知识库位置不依赖会话、不依赖用户工作区、不落库。
     * 上一版为了「贴近来源会话」把知识库放进用户工作区，结果同一个目录被两套规则
     * 算出两个位置，磁盘上真的出现两份。现在回归唯一规则。
     */
    public Path agentDir(Long agentId) {
        if (agentId == null || agentId <= 0) {
            throw new BizException(400, "缺少有效的 Agent id，无法定位知识库");
        }
        Path root = rootDir();
        Path target = root.resolve("agent-" + agentId).normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new BizException(400, "知识库路径越界，已拒绝");
        }
        return target;
    }

    /**
     * 确保知识库存在；首次创建时写一份 README 说明。
     *
     * <p>已有 README 时不覆盖——那可能是作者自己改过的。
     */
    public Path ensureAgentDir(Long agentId, String agentName) {
        Path dir = agentDir(agentId);
        try {
            Files.createDirectories(dir);
            Path readme = dir.resolve("README.md");
            if (!Files.exists(readme)) {
                Files.writeString(readme, defaultReadme(agentId, agentName), StandardCharsets.UTF_8);
                log.info("已初始化 Agent {} 的知识库与 README: {}", agentId, dir);
            }
        } catch (IOException e) {
            // 建不出来不该让 Agent 建不出来：注入会退化成「无知识库」，对话仍可用
            log.warn("初始化 Agent {} 知识库失败({}): {}", agentId, dir, e.getMessage());
        }
        return dir;
    }

    /** 默认 README 内容。 */
    private String defaultReadme(Long agentId, String agentName) {
        String title = StringUtils.hasText(agentName) ? agentName.trim() : "Agent " + agentId;
        return """
                # %s

                这个目录是本 Agent 的**知识库**。每次开启新会话时，这里的内容会被读取并注入给模型，
                因此在这里放的文件相当于「这个 Agent 的长期设定与工具手册」。

                ## 放什么

                - 业务背景、术语表、判断标准（让模型知道「这个 Agent 是干什么的」）
                - 固定的模板、话术、检查清单
                - 需要反复使用的脚本（开新会话时会被复制进会话目录，模型可以直接执行）

                ## 注意

                - 这里的内容对所有被授权的使用者可见，**不要放口令、密钥等敏感信息**；
                - 各会话的产出写在各自的会话目录里，不会混到这里；
                - 单个文件与整体注入都有体积上限，太大的文件会被截断。
                """
                .formatted(title);
    }

    /**
     * 生成「知识库」的描述文本，供注入提示词。
     *
     * <p>包含两部分：
     * <ol>
     *   <li><b>文件清单</b>（名字 + 体积）；</li>
     *   <li><b>每个文本文件的正文</b>——只列清单的话，模型知道「有这么个文件」
     *       却看不到内容，等于没有知识库。</li>
     * </ol>
     *
     * <p>体积三重约束：文件数 {@link #MAX_LISTED}、单文件 {@link #MAX_SINGLE_FILE_BYTES}、
     * 总正文 {@link #MAX_KNOWLEDGE_CHARS}。这段内容每轮都进上下文，放任增长等于持续烧 token。
     *
     * @return 描述文本；知识库不存在或为空时返回空串（调用方据此跳过注入）
     */
    public String describeAgentDir(Long agentId) {
        if (agentId == null) {
            return "";
        }
        Path dir;
        try {
            dir = agentDir(agentId);
        } catch (Exception e) {
            return "";
        }
        if (!Files.isDirectory(dir)) {
            return "";
        }
        List<Path> files = listKnowledgeFiles(dir);
        if (files.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 本 Agent 的知识库\n\n");
        sb.append("以下文件已随本会话复制到你的工作目录，可直接读取或执行：\n\n");
        int budget = MAX_KNOWLEDGE_CHARS;
        for (Path file : files) {
            String name = file.getFileName().toString();
            sb.append("- ").append(name);
            try {
                sb.append("（").append(Files.size(file)).append(" 字节）");
            } catch (IOException ignored) {
                /* 取不到体积就只列名字 */
            }
            sb.append('\n');
        }
        for (Path file : files) {
            if (budget <= 0) {
                sb.append("\n…（知识库内容较多，以上为截断后的部分）\n");
                break;
            }
            String text = readTextQuietly(file);
            if (text == null || text.isBlank()) {
                // 二进制或读不出来：跳过正文，文件名已在清单里列过
                continue;
            }
            String trimmed = text.trim();
            if (trimmed.length() > budget) {
                trimmed = trimmed.substring(0, budget) + "\n…（已截断）";
            }
            budget -= trimmed.length();
            sb.append("\n### ")
                    .append(file.getFileName())
                    .append("\n\n")
                    .append(trimmed)
                    .append('\n');
        }
        return sb.toString();
    }

    /** 列出知识库里的文本文件（不递归，按名字排序保证注入内容稳定）。 */
    private List<Path> listKnowledgeFiles(Path dir) {
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .limit(MAX_LISTED)
                    .toList();
        } catch (IOException e) {
            log.warn("列出知识库文件失败 {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    /** 读文本文件；二进制或超限时返回 null。 */
    private String readTextQuietly(Path file) {
        try {
            if (Files.size(file) > MAX_SINGLE_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            for (byte b : bytes) {
                if (b == 0) {
                    return null; // 含 NUL：按二进制处理
                }
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("读取知识文件失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    /**
     * 把一段文本写进知识库（已存在则覆盖）。
     *
     * @return 是否写入成功
     */
    public boolean writeAgentFile(Long agentId, String fileName, String content) {
        if (agentId == null || !StringUtils.hasText(fileName) || content == null) {
            return false;
        }
        String name = fileName.trim();
        // 文件名不接受路径分隔符：这是「往知识库写一个文件」，不是「任意路径写文件」
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            log.warn("拒绝写入非法文件名: {}", fileName);
            return false;
        }
        try {
            Path dir = agentDir(agentId);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            log.warn("写入 Agent {} 的 {} 失败: {}", agentId, fileName, e.getMessage());
            return false;
        }
    }

    // ==================================================================
    // 会话沙箱（每个会话一个，路径只由 sessionUuid 决定）
    // ==================================================================

    /**
     * 会话沙箱目录：{@code {root}/_sessions/{uuid}}。
     *
     * <p>与 {@code agent-*} 平级，<b>不嵌在知识库里</b>：
     * 沙箱是「模型可写」的，知识库是「作者维护」的，混在一起会让
     * 「删会话时别删掉知识库」这类判断一路加补丁。
     */
    public Path sessionDir(String sessionUuid) {
        String uuid = requireUuid(sessionUuid);
        Path root = rootDir();
        Path base = root.resolve(SESSIONS_DIR).normalize();
        Path target = base.resolve(uuid).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new BizException(400, "会话目录越界，已拒绝");
        }
        return target;
    }

    /**
     * 为会话创建沙箱，并把该 Agent 的知识库文件复制进去。
     *
     * <h2>为什么必须复制</h2>
     *
     * <p>工具（run_command 等）只能在自己的沙箱里动作。知识库是跨会话共享的只读素材，
     * 若不让它出现在沙箱里，模型会陷入「文档里有这个脚本，但我执行不了」的窘境——
     * 那正是「没有脚本怎么执行」这个问题的答案所在。
     *
     * <p>复制而不是软链：软链在小工具/权限边界下行为不一（Windows 需要额外权限），
     * 而这里的数据量很小（有体积上限），复制的可靠性更高。
     *
     * <p>复制失败不影响会话可用：只是少了知识文件，模型仍能正常对话。
     *
     * @param sessionUuid 会话 uuid
     * @param agentId 所属 Agent（null 表示非 Agent 会话，不复制知识库）
     * @return 沙箱目录
     */
    public Path createSessionDir(String sessionUuid, Long agentId) {
        Path dir = sessionDir(sessionUuid);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new BizException(
                    500, "创建会话目录失败(" + dir + "): " + e.getMessage() + "；可在配置中指定 harness.agent-session-dir");
        }
        if (agentId != null) {
            int copied = copyKnowledgeIntoSession(agentId, dir);
            if (copied > 0) {
                log.info("已把 Agent {} 知识库的 {} 个文件复制进会话 {}", agentId, copied, sessionUuid);
            }
        }
        return dir;
    }

    /**
     * 把知识库文件复制进会话沙箱（同名不覆盖）。
     *
     * <p>不覆盖是有意的：会话里可能已经改过那个脚本，重开会话时才该用知识库的版本。
     *
     * @return 复制成功的文件数
     */
    private int copyKnowledgeIntoSession(Long agentId, Path sessionDir) {
        Path knowledge;
        try {
            knowledge = agentDir(agentId);
        } catch (Exception e) {
            return 0;
        }
        if (!Files.isDirectory(knowledge)) {
            return 0;
        }
        Path target = sessionDir.toAbsolutePath().normalize();
        int[] copied = {0};
        try (Stream<Path> walk = Files.walk(knowledge, 4)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !hasSkippedSegment(knowledge, p))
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
                            Path dest = target.resolve(knowledge.relativize(p)).normalize();
                            if (!dest.startsWith(target) || Files.exists(dest)) {
                                return;
                            }
                            if (dest.getParent() != null) {
                                Files.createDirectories(dest.getParent());
                            }
                            Files.copy(p, dest);
                            copied[0]++;
                        } catch (IOException e) {
                            log.warn("复制知识文件失败 {}: {}", p, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            log.warn("遍历知识库失败 {}: {}", knowledge, e.getMessage());
        }
        return copied[0];
    }

    /** 路径中是否含有要跳过的目录。 */
    private boolean hasSkippedSegment(Path root, Path file) {
        for (Path seg : root.relativize(file)) {
            String name = seg.toString();
            if (COPY_SKIP_DIRS.contains(name)) {
                return true;
            }
            // 跳过所有 Agent 知识库目录（agent-*）与沙箱目录（_sessions）：
            // 从 root 或某个 Agent 目录复制时，若不跳过会把它们搬进目标里，
            // 形成 agent-1/agent-1 或 agent-1/_sessions 这类自我嵌套。
            if (name.startsWith("agent-") || SESSIONS_DIR.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 删除会话沙箱（目录不存在视为成功）。
     *
     * <p>只删 {@code _sessions/{uuid}}，绝不碰知识库。
     */
    public void deleteSessionDir(String sessionUuid) {
        if (!StringUtils.hasText(sessionUuid)) {
            return;
        }
        try {
            deleteRecursively(sessionDir(sessionUuid));
        } catch (BizException e) {
            // 非 UUID 形态：fail-closed，什么都不删
            log.warn("拒绝删除非法会话目录（目录名不是 UUID）: {}", sessionUuid);
        }
    }

    /**
     * 删除知识库（只在 Agent 记录本身被删除时调用）。
     *
     * <p>日常删会话不碰这里：知识库是作者维护的，必须保留。
     */
    public void deleteAgentDir(Long agentId) {
        if (agentId == null) {
            return;
        }
        try {
            deleteRecursively(agentDir(agentId));
            log.info("已清理 Agent {} 的知识库: {}", agentId, agentDir(agentId));
        } catch (Exception e) {
            log.warn("清理 Agent {} 知识库失败: {}", agentId, e.getMessage());
        }
    }

    /** 递归删除目录（不存在视为成功）。 */
    private void deleteRecursively(Path target) {
        if (target == null || !Files.exists(target)) {
            return;
        }
        Path abs = target.toAbsolutePath().normalize();
        // 安全底线：不能删根目录本身
        if (abs.equals(rootDir()) || abs.getParent() == null) {
            log.warn("拒绝删除过浅的目录: {}", abs);
            return;
        }
        try (Stream<Path> walk = Files.walk(abs)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除文件失败 {}: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("清理目录失败 {}: {}", abs, e.getMessage());
        }
    }

    // ==================================================================
    // 复制：把某个目录的产物收进知识库（转出 Agent / 发布时用）
    // ==================================================================

    /**
     * 把一个目录里的文件复制进 Agent 知识库（同名不覆盖）。
     *
     * <h2>典型用途</h2>
     *
     * <p>用户在一个项目会话里做出了规范/模板/脚本，转成 Agent 时要把这些东西带上。
     * 复制进知识库之后，<b>每次开新会话都会再复制进沙箱</b>，于是模型既能读到也能执行。
     *
     * <h2>安全与体积</h2>
     *
     * <p>这不是权限校验（调用方已鉴权），而是防「一次误操作搬空整盘」：
     * <ul>
     *   <li>拒绝文件系统根、用户主目录本身、家目录下的凭据目录（{@code .ssh}/{@code .aws} 等）；</li>
     *   <li>放行本应用自己的数据目录——临时会话就在 {@code temp_dir} 下，
     *       拒绝它会让最常见场景失效；</li>
     *   <li>跳过 {@code .git}/{@code node_modules} 等；单文件 2MB、总计 200 个上限。</li>
     * </ul>
     *
     * @param agentId 目标 Agent
     * @param sourcePath 来源目录（会话工作区）
     * @return 复制成功的文件数
     */
    public int copyIntoKnowledge(Long agentId, String sourcePath) {
        if (agentId == null || !StringUtils.hasText(sourcePath)) {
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
        if (isTooBroadSource(source)) {
            log.warn("拒绝从过于宽泛的目录复制（疑似误配置）: {}", source);
            return 0;
        }
        Path target;
        try {
            target = agentDir(agentId);
            Files.createDirectories(target);
        } catch (Exception e) {
            log.warn("创建 Agent {} 知识库失败: {}", agentId, e.getMessage());
            return 0;
        }
        Path targetAbs = target.toAbsolutePath().normalize();
        // 只防「自己复制到自己」与「把知识库当来源」
        if (source.equals(targetAbs) || source.startsWith(targetAbs)) {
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
                            Path dest = targetAbs.resolve(source.relativize(p)).normalize();
                            if (!dest.startsWith(targetAbs) || Files.exists(dest)) {
                                return;
                            }
                            if (dest.getParent() != null) {
                                Files.createDirectories(dest.getParent());
                            }
                            Files.copy(p, dest);
                            copied[0]++;
                        } catch (IOException e) {
                            log.warn("复制文件到知识库失败 {}: {}", p, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            log.warn("遍历来源目录失败 {}: {}", source, e.getMessage());
        }
        if (copied[0] > 0) {
            log.info("已把 {} 个文件复制进 Agent {} 的知识库", copied[0], agentId);
        }
        return copied[0];
    }

    /**
     * 判断来源是否「过于宽泛」。
     *
     * <p>顺序很重要：<b>先放行本应用自己的目录</b>，再拒根、拒家目录、拒凭据目录。
     * 上一版把「家目录下第一段以 . 开头」一律拒绝，结果连本应用自己的
     * {@code ~/.deepseek-harness/temp_dir/...} 也被拒了——那是最常见的来源。
     */
    private boolean isTooBroadSource(Path source) {
        if (isOwnDataPath(source)) {
            return false;
        }
        if (source.getParent() == null) {
            return true;
        }
        Path home;
        try {
            String h = System.getProperty("user.home");
            if (!StringUtils.hasText(h)) {
                return false;
            }
            home = Path.of(h).toAbsolutePath().normalize();
        } catch (Exception e) {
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
        // 家目录下的隐藏目录：凭据与系统配置聚集地
        return rel.getName(0).toString().startsWith(".");
    }

    /** 是否属于本应用管理的数据目录。 */
    private boolean isOwnDataPath(Path source) {
        try {
            Path abs = source.toAbsolutePath().normalize();
            if (abs.startsWith(rootDir()) || abs.startsWith(dataRoot())) {
                return true;
            }
        } catch (Exception ignored) {
            /* ignore */
        }
        return false;
    }

    /**
     * 判断某个路径是否位于 Agent 目录根之下（用于删除前的安全判定）。
     */
    public boolean isAgentPath(String path) {
        if (!StringUtils.hasText(path)) {
            return false;
        }
        try {
            Path candidate = Path.of(path.trim()).toAbsolutePath().normalize();
            return candidate.startsWith(rootDir());
        } catch (Exception e) {
            return false;
        }
    }

    /** 校验会话 uuid：只接受 UUID 形态，避免任何形式的路径拼接注入。 */
    private String requireUuid(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少会话标识，无法定位目录");
        }
        String uuid = value.trim();
        if (!UUID_LIKE.matcher(uuid).matches()) {
            throw new BizException(400, "会话标识格式非法，拒绝用于目录名");
        }
        return uuid;
    }
}
