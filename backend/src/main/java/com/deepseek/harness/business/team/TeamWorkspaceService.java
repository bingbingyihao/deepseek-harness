package com.deepseek.harness.business.team;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 项目群的目录管理：群根目录、共享区、各角色沙箱。
 *
 * <p>固定结构（一个群一个隔离世界）：
 *
 * <pre>
 *   {父目录}/                          ← harness.team-work-dir，默认 {数据目录}/teams
 *     └── {群uuid}/
 *          ├── shared/                 ← 共享区：各环节交付的产物，由后端中转写入
 *          └── sandbox/{roleKey}/      ← 一个角色一个沙箱，互不可见
 * </pre>
 *
 * <p><b>安全性</b>：所有目录名只由后端生成的 UUID 与<b>已校验过的 roleKey</b> 拼接，
 * 路径片段一律不接受任意外部输入。roleKey 必须是 {@link TeamRoles} 里登记过的值，
 * 且额外做一次「不含路径分隔符」的字符校验——与 UUID 校验同源的思路：
 * 即便将来角色表被改坏，也不允许拼接出 {@code ..} 之类的越界片段。
 *
 * <p>为什么沙箱是「真目录」而不是逻辑隔离：现有全部文件/命令类工具都以
 * {@code ToolContext.root} 为边界（见 {@code ToolContext#resolve} 的越界与符号链接逃逸防护）。
 * 每个角色 agent 的会话工作区指向自己的沙箱目录，隔离就自动成立，
 * 不需要为群聊另做一套权限判定——少一套机制就少一类绕过。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamWorkspaceService {

    /** 默认父目录名（位于数据目录之下）。 */
    private static final String DEFAULT_DIR_NAME = "teams";

    /** 数据目录未配置时的兜底根目录（与 CryptoService / TempSessionService 保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    /** 共享区目录名。 */
    public static final String SHARED_DIR = "shared";

    /** 沙箱父目录名。 */
    public static final String SANDBOX_DIR = "sandbox";

    private final HarnessProperties props;

    /**
     * 项目群父目录（绝对路径，不保证已存在）。
     *
     * <p>优先取 {@code harness.team-work-dir}；未配置时落到数据目录下的 {@code teams}。
     */
    public Path parentDir() {
        String configured = props.getTeamWorkDir();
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
     * 为项目群创建根目录（含 shared/ 与 sandbox/），返回群根目录绝对路径。
     *
     * @param groupUuid 后端生成的群 uuid（唯一入参，且必须是合法 UUID）
     */
    public Path createGroupDirs(String groupUuid) {
        String uuid = requireUuid(groupUuid);
        Path parent = parentDir();
        Path root = parent.resolve(uuid).normalize();
        // 双保险：即便 uuid 校验被将来改坏，也不允许落点逃出父目录
        if (!root.startsWith(parent) || root.equals(parent)) {
            throw new BizException(400, "项目群目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(root.resolve(SHARED_DIR));
            Files.createDirectories(root.resolve(SANDBOX_DIR));
        } catch (IOException e) {
            throw new BizException(
                    500, "创建项目群目录失败(" + root + "): " + e.getMessage() + "；可在配置中指定 harness.team-work-dir");
        }
        log.info("已为项目群 {} 创建目录 {}", uuid, root);
        return root;
    }

    /**
     * 为某个角色创建（或复用）沙箱目录。
     *
     * @param groupRoot 群根目录绝对路径
     * @param roleKey 角色标识（必须是已登记角色，且不含路径分隔符）
     */
    public Path ensureSandbox(Path groupRoot, String roleKey) {
        String key = requireRoleKey(roleKey);
        Path sandbox = groupRoot.resolve(SANDBOX_DIR).resolve(key).normalize();
        if (!sandbox.startsWith(groupRoot) || sandbox.equals(groupRoot)) {
            throw new BizException(400, "沙箱目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(sandbox);
        } catch (IOException e) {
            throw new BizException(500, "创建沙箱目录失败(" + sandbox + "): " + e.getMessage());
        }
        return sandbox;
    }

    /**
     * 群共享区目录（不存在则创建）。
     *
     * @param groupRoot 群根目录绝对路径
     */
    public Path sharedDir(Path groupRoot) {
        Path shared = groupRoot.resolve(SHARED_DIR).normalize();
        if (!shared.startsWith(groupRoot)) {
            throw new BizException(400, "共享区目录越界，已拒绝访问");
        }
        try {
            Files.createDirectories(shared);
        } catch (IOException e) {
            throw new BizException(500, "创建共享区目录失败(" + shared + "): " + e.getMessage());
        }
        return shared;
    }

    /**
     * 判断某个路径是否位于团队群父目录之内（删除群时据此决定能否连文件一起清）。
     *
     * <p>与 {@code TempSessionService#isTempPath} 同一思路：宁可少删，也不能删错——
     * 目录名不是群 UUID 的一律不碰（fail-closed）。
     */
    public boolean isTeamPath(String path) {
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
     * 递归删除项目群目录（目录不存在视为成功）。
     *
     * <p>只接受 UUID 形态的目录名：删除的入参来自 {@code team_group.root_path} 的最后一段，
     * 若此处只做 {@code startsWith(parent)} 校验，一个名为 {@code ..} 的条目会被 normalize
     * 解析成父目录的上级，仍以 parent 开头、校验通过，随后被递归删除。
     * 因此必须与创建路径用同一把尺子。
     */
    public void deleteGroupDir(String groupUuid) {
        if (!StringUtils.hasText(groupUuid)) {
            return;
        }
        String uuid;
        try {
            uuid = requireUuid(groupUuid);
        } catch (BizException e) {
            log.warn("拒绝对非项目群目录执行递归删除（目录名不是群 UUID）: {}", groupUuid);
            return;
        }
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        if (!target.startsWith(parent) || target.equals(parent)) {
            log.warn("拒绝删除越界的项目群目录: {}", target);
            return;
        }
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(target)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除项目群文件失败 {}: {}", p, e.getMessage());
                }
            }
            log.info("已清理项目群目录 {}", target);
        } catch (IOException e) {
            log.warn("清理项目群目录失败 {}: {}", target, e.getMessage());
        }
    }

    /** 校验群 uuid：只接受 UUID 形态，避免任何形式的路径拼接注入。 */
    private String requireUuid(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少项目群标识，无法创建目录");
        }
        String uuid = value.trim();
        if (!uuid.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new BizException(400, "项目群标识格式非法，拒绝用于目录名");
        }
        return uuid;
    }

    /**
     * 校验 roleKey：必须是已登记角色，且只允许小写字母、数字与下划线。
     *
     * <p>双重校验的理由：角色表是「业务白名单」，字符校验是「路径安全底线」。
     * 两者都不依赖对方的正确性，任一处出问题都不会导致目录穿越。
     */
    private String requireRoleKey(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少角色标识，无法创建沙箱");
        }
        String key = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!key.matches("[a-z0-9_]{1,32}")) {
            throw new BizException(400, "角色标识格式非法，拒绝用于目录名: " + value);
        }
        if (TeamRoles.find(key).isEmpty()) {
            throw new BizException(400, "未知角色: " + value);
        }
        return key;
    }
}
