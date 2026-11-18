package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 临时会话的目录管理：每次开临时会话，在配置的父目录下按会话 uuid 建一个独立子目录作为工作区。
 *
 * <p>为什么需要它：本工具的很多对话只是「问一句、跑个命令看结果」，不值得让用户先挑一个文件夹。
 * 但如果随手用当前目录或系统临时目录，产物会散落在各处、互相干扰，也可能污染用户自己的项目。
 * 因此固定一套结构：
 *
 * <pre>
 *   {父目录}/                  ← harness.temp-session-dir，默认 {数据目录}/temp_dir
 *     ├── {会话uuid-1}/        ← 一个临时会话一个目录，互不可见
 *     ├── {会话uuid-2}/
 *     └── ...
 * </pre>
 *
 * <p>安全性：目录名只由后端生成的 UUID 拼接，<b>不接受任何外部输入</b>，因此不存在
 * 路径穿越问题；创建前仍会用规范化后的路径校验一次，确保最终落点确实在父目录之内。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TempSessionService {

    /** 默认父目录名（位于数据目录之下）。 */
    private static final String DEFAULT_DIR_NAME = "temp_dir";

    /** 数据目录未配置时的兜底根目录（与 CryptoService 的密钥文件位置保持一致）。 */
    private static final String DEFAULT_DATA_DIR = ".deepseek-harness";

    /** 临时工作区的展示名前缀（后接创建时间）。 */
    private static final String DEFAULT_READABLE_NAME = "临时会话";

    /** 可读名里的时间格式：只到分钟，够区分同一天的多次尝试。 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    /** 会话 uuid 的形态：工作区名若是它，说明是早期版本按目录名自动命名的临时工作区。 */
    private static final java.util.regex.Pattern UUID_LIKE = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final HarnessProperties props;

    /**
     * 临时会话的父目录（绝对路径，不保证已存在）。
     *
     * <p>优先取 {@code harness.temp-session-dir}；未配置时落到数据目录下的 {@code temp_dir}。
     */
    public Path parentDir() {
        String configured = props.getTempSessionDir();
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
     * 为临时会话创建独立工作目录并返回其绝对路径。
     *
     * @param sessionUuid 后端生成的会话 uuid（唯一入参，且必须是合法 UUID）
     * @return 新建目录的绝对路径
     */
    public Path createWorkDir(String sessionUuid) {
        String uuid = requireUuid(sessionUuid);
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        // 双保险：即便 uuid 校验被将来改坏，也不允许落点逃出父目录
        if (!target.startsWith(parent)) {
            throw new BizException(400, "临时会话目录越界，已拒绝创建");
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new BizException(
                    500, "创建临时会话目录失败(" + target + "): " + e.getMessage() + "；可在配置中指定 harness.temp-session-dir");
        }
        log.info("已为临时会话 {} 创建工作目录 {}", uuid, target);
        return target;
    }

    /**
     * 删除临时会话的工作目录（递归）。目录不存在视为成功。
     *
     * <p><b>目录名必须与 {@link #createWorkDir} 同源校验</b>：删除的入参并非直接来自 UUID，
     * 而是由调用方从 {@code workspace.path} 取最后一段（见 {@code SessionService#delete}），
     * 而该路径可由用户通过 {@code POST /api/v1/workspaces} 指定为任意值。若此处只做
     * {@code startsWith(parent)} 校验，一个名为 {@code ..} 的条目会被 {@code normalize()}
     * 解析成父目录的上级目录——它仍以 parent 开头、校验通过，随后被 {@code Files.walk}
     * 递归删除。因此这里必须与创建路径用同一把尺子：只接受 UUID 形态的目录名。
     */
    public void deleteWorkDir(String sessionUuid) {
        if (!StringUtils.hasText(sessionUuid)) {
            return;
        }
        String uuid;
        try {
            uuid = requireUuid(sessionUuid);
        } catch (BizException e) {
            // 非 UUID 的目录名不是本服务创建的临时目录，一律不碰（fail-closed）
            log.warn("拒绝对非临时目录执行递归删除（目录名不是会话 UUID）: {}", sessionUuid);
            return;
        }
        Path parent = parentDir();
        Path target = parent.resolve(uuid).normalize();
        if (!target.startsWith(parent) || target.equals(parent)) {
            log.warn("拒绝删除越界的临时目录: {}", target);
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
                    log.warn("删除临时文件失败 {}: {}", p, e.getMessage());
                }
            });
            log.info("已清理临时会话目录 {}", target);
        } catch (IOException e) {
            log.warn("清理临时会话目录失败 {}: {}", target, e.getMessage());
        }
    }

    /**
     * 判断某个工作区路径是否位于临时会话父目录之内。
     *
     * <p>用于区分「临时会话」与「用户自己的项目会话」：删除会话时，只有临时目录才连文件一起删，
     * 用户的项目目录绝不能被连带清理。
     */
    public boolean isTempPath(String path) {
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
     * 临时会话工作区的可读名称（非临时路径返回 null）。
     *
     * <p>为什么需要它：临时目录名必须是会话 uuid（删除时的安全判据只认 UUID 目录名），
     * 而工作区名默认取目录名——侧栏就会出现一串 {@code 9f3c8a1e-4b2d-…} 这样的分组头，
     * 用户完全看不出那是什么，也分不清哪个是「刚才随手试的」。
     *
     * <p>时间取目录的最后修改时间（目录刚建时即创建时间）：不额外查库，也不会因为
     * 会话改名而漂移。取不到时间时退回固定文案，<b>绝不返回 uuid</b>。
     */
    public String readableName(String path) {
        if (!isTempPath(path)) {
            return null;
        }
        String stamp = null;
        try {
            Path dir = Path.of(path.trim()).toAbsolutePath().normalize();
            if (Files.exists(dir)) {
                LocalDateTime time =
                        LocalDateTime.ofInstant(Files.getLastModifiedTime(dir).toInstant(), ZoneId.systemDefault());
                stamp = time.format(TIME_FORMAT);
            }
        } catch (Exception e) {
            log.debug("读取临时目录 {} 的时间失败: {}", path, e.getMessage());
        }
        return stamp == null ? DEFAULT_READABLE_NAME : DEFAULT_READABLE_NAME + " · " + stamp;
    }

    /**
     * 工作区名是否只是一个 uuid。
     *
     * <p>用于把早期版本留下的临时工作区（名就是会话 uuid）在展示时改写成可读名：
     * 那些数据已经落库，不重命名就只能对着 uuid 看。
     */
    public boolean nameLooksLikeUuid(String name) {
        return StringUtils.hasText(name) && UUID_LIKE.matcher(name.trim()).matches();
    }

    /** 校验会话 uuid：只接受 UUID 形态，避免任何形式的路径拼接注入。 */
    private String requireUuid(String value) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, "缺少会话标识，无法创建临时目录");
        }
        String uuid = value.trim();
        if (!uuid.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new BizException(400, "会话标识格式非法，拒绝用于目录名");
        }
        return uuid;
    }

    /**
     * 统计某个临时目录里有多少文件、占用多少字节（删除前向用户说明后果）。
     *
     * <p>临时会话删掉就连目录一起清，而用户往往不知道里面已经攒了多少产物。
     * 删除确认框若只说「删除后不可恢复」，等于没说清楚删的是什么。
     *
     * @return {文件数, 总字节数}；路径不是临时目录或不存在时返回 {0, 0}
     */
    public long[] statWorkDir(String path) {
        if (!isTempPath(path)) {
            return new long[] {0, 0};
        }
        Path dir;
        try {
            dir = Path.of(path.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            return new long[] {0, 0};
        }
        if (!Files.isDirectory(dir)) {
            return new long[] {0, 0};
        }
        long files = 0;
        long bytes = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.toList()) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                files++;
                try {
                    bytes += Files.size(p);
                } catch (IOException ignored) {
                    // 单个文件读不到大小就只计数，不影响整体统计
                }
            }
        } catch (Exception e) {
            log.debug("统计临时目录 {} 失败: {}", dir, e.getMessage());
        }
        return new long[] {files, bytes};
    }
}
