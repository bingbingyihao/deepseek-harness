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
 * 群工作目录管理：一个群一个目录，全群成员共用。
 *
 * <pre>
 *   {父目录}/                    ← harness.team-work-dir，默认 {数据目录}/teams
 *     └── {群uuid}/              ← 该群的工作目录：组长与所有帮手都在这一个目录里干活
 * </pre>
 *
 * <p><b>为什么不再有 per-role 沙箱</b>：早期实现给每个角色一个私有沙箱，产物要靠后端
 * 从沙箱「中转复制」到 shared/ 才能被别人看见。这套机制带来三份额外成本——
 * 每个角色一套目录、一条复制链路、以及「只读角色交不出文件所以后端代写文档」的特例——
 * 而它换来的隔离，在「所有人都在为一个共同目标干活」的场景里本就不需要。
 * 现在群里就是一张桌子：谁写的文件别人都能看见，改错了也能看见。
 *
 * <p><b>安全性</b>：目录名只由后端生成的 UUID 拼接，不接受任何外部输入。
 * 删除时同样只认 UUID 形态的目录名（见 {@link #deleteGroupDir}）——宁可少删，不能删错。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamWorkspaceService {

    /** 默认父目录名（位于数据目录之下）。 */
    private static final String DEFAULT_DIR_NAME = "teams";

    /** 数据目录未配置时的兜底根目录（与 CryptoService / TempSessionService 保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    private final HarnessProperties props;

    /**
     * 群父目录（绝对路径，不保证已存在）。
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
     * 为群创建（或复用）工作目录，返回其绝对路径。
     *
     * @param groupUuid 后端生成的群 uuid（唯一入参，且必须是合法 UUID）
     */
    public Path createGroupDir(String groupUuid) {
        String uuid = requireUuid(groupUuid);
        Path parent = parentDir();
        Path root = parent.resolve(uuid).normalize();
        // 双保险：即便 uuid 校验被将来改坏，也不允许落点逃出父目录
        if (!root.startsWith(parent) || root.equals(parent)) {
            throw new BizException(400, "群目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new BizException(500, "创建群目录失败(" + root + "): " + e.getMessage() + "；可在配置中指定 harness.team-work-dir");
        }
        log.info("已为群 {} 准备工作目录 {}", uuid, root);
        return root;
    }

    /**
     * 判断某个路径是否位于群父目录之内（删除群时据此决定能否连文件一起清）。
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
     * 递归删除群目录（目录不存在视为成功）。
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
            log.warn("拒绝对非群目录执行递归删除（目录名不是群 UUID）: {}", groupUuid);
            return;
        }
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        if (!target.startsWith(parent) || target.equals(parent)) {
            log.warn("拒绝删除越界的群目录: {}", target);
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
                    log.warn("删除群文件失败 {}: {}", p, e.getMessage());
                }
            }
            log.info("已清理群目录 {}", target);
        } catch (IOException e) {
            log.warn("清理群目录失败 {}: {}", target, e.getMessage());
        }
    }

    /** 校验群 uuid：只接受 UUID 形态，避免任何形式的路径拼接注入。 */
    private String requireUuid(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少群标识，无法创建目录");
        }
        String uuid = value.trim();
        if (!uuid.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new BizException(400, "群标识格式非法，拒绝用于目录名");
        }
        return uuid;
    }
}
