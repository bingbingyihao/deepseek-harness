package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Agent 会话的工作目录管理：一个会话一个目录，名字就是会话 uuid。
 *
 * <pre>
 *   {父目录}/                      ← harness.agent-session-dir
 *     ├── {会话uuid-1}/           ← 一个 Agent 会话一个目录，互不可见
 *     ├── {会话uuid-2}/
 *     └── ...
 * </pre>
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
