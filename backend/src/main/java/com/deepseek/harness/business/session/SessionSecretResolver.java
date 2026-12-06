package com.deepseek.harness.business.session;

import com.deepseek.harness.business.config.HarnessProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 会话签名密钥的解析：把「密钥从哪来」与「令牌怎么签」分开。
 *
 * <h2>为什么需要这个类</h2>
 *
 * <p>原实现（{@code TokenService.resolveKey}）在没配 {@code harness.auth-token} 时，
 * 用 {@code new SecureRandom()} 每次启动生成一把新密钥，后果是
 * <b>每次重启所有登录态失效</b>。这个行为在文档里写了「务必设置 HARNESS_TOKEN」，
 * 但那是个「不设就默默坏掉、且只有用户能感觉到」的配置项——
 * 本地/内网部署基本不会去设它，于是「重启就掉登录」成了默认体验。
 *
 * <h2>三级回落（优先级从高到低）</h2>
 *
 * <ol>
 *   <li>{@code harness.session-secret}：本分支新增，语义专一（只用于会话签名）；</li>
 *   <li>{@code harness.auth-token}：既有配置。保留这一级，是为了让已经设了
 *       {@code HARNESS_TOKEN} 的老部署升级后<b>不用改任何配置</b>；</li>
 *   <li>数据目录下的 {@code .session.key}：都没有时生成一把随机密钥并<b>落盘持久化</b>。
 *       这是让「不配置也不会掉登录」成为默认行为的关键。</li>
 * </ol>
 *
 * <h2>为什么密钥文件读不出来时必须报错，绝不重新生成</h2>
 *
 * <p>这是从 {@code CryptoService} 抄来的教训：如果文件损坏就默默生成新的，
 * 表现是「某次重启后所有人都掉线」，而且<b>没有任何错误日志能解释为什么</b>。
 * 宁可启动失败并打印明确原因（修好或删掉文件即可），也不要静默地把所有人踢下线。
 *
 * <h2>为什么不复用 CryptoService 的 .secret.key</h2>
 *
 * <p>那是「凭证存储加密」主密钥，与「会话签名」是两个用途。混用会让
 * 「旋转其中一把」变得不可能——换存储密钥不该导致全员掉线，反之亦然。
 * <b>分开存，各管一件事。</b>
 */
@Slf4j
@Component
public class SessionSecretResolver {

    /** 密钥文件（位于 {@code harness.data-dir} 下）。 */
    static final String KEY_FILE_NAME = ".session.key";

    /** 派生后固定 32 字节：HMAC 允许任意长度，但定长能避免「配了 3 个字符的弱口令」这类误用。 */
    private static final int KEY_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;

    /** 密钥来源，供启动日志说明「我的登录态凭什么稳定/不稳定」。 */
    private final String source;

    public SessionSecretResolver(HarnessProperties props) {
        Resolved resolved = resolve(props);
        this.key = resolved.key();
        this.source = resolved.source();
        log.info("[会话] 签名密钥来源：{}", source);
    }

    /** 签名密钥（32 字节，已派生）。调用方不应缓存或外传。 */
    public byte[] key() {
        return key;
    }

    /** 密钥来源的人类可读描述（仅用于日志与排障）。 */
    public String source() {
        return source;
    }

    private record Resolved(byte[] key, String source) {}

    private static Resolved resolve(HarnessProperties props) {
        // 1) 专用于会话签名的配置
        if (StringUtils.hasText(props.getSessionSecret())) {
            return new Resolved(
                    sha256(props.getSessionSecret().trim().getBytes(StandardCharsets.UTF_8)),
                    "配置 harness.session-secret");
        }
        // 2) 既有配置（向后兼容：设了 HARNESS_TOKEN 的老部署无需改动）
        if (StringUtils.hasText(props.getAuthToken())) {
            return new Resolved(
                    sha256(props.getAuthToken().trim().getBytes(StandardCharsets.UTF_8)), "配置 harness.auth-token");
        }
        // 3) 数据目录密钥文件
        Path file = keyFile(props);
        if (Files.exists(file)) {
            return new Resolved(readKeyFile(file), "密钥文件 " + file);
        }
        return new Resolved(generateKeyFile(file), "新生成的密钥文件 " + file);
    }

    /**
     * 读取已存在的密钥文件。
     *
     * <p><b>任何异常都抛出，绝不回退到「重新生成一把」</b>：
     * 那等价于悄悄把所有用户踢下线，且日志里看不出原因。
     */
    private static byte[] readKeyFile(Path file) {
        try {
            byte[] raw = Base64.getDecoder()
                    .decode(Files.readString(file, StandardCharsets.UTF_8).trim());
            if (raw.length != KEY_BYTES) {
                throw new IOException("密钥长度应为 " + KEY_BYTES + " 字节，实际 " + raw.length);
            }
            return raw;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "读取会话签名密钥失败(" + file + "): " + e.getMessage()
                            + "；请修复该文件内容（Base64 编码的 32 字节），或删除它让系统重新生成"
                            + "（删除会导致所有已登录用户需要重新登录）",
                    e);
        }
    }

    /** 首次启动生成随机密钥并落盘：这是「不配置也不会掉登录」的兜底。 */
    private static byte[] generateKeyFile(Path file) {
        try {
            byte[] fresh = new byte[KEY_BYTES];
            RANDOM.nextBytes(fresh);
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, Base64.getEncoder().encodeToString(fresh), StandardCharsets.UTF_8);
            tightenPermissions(file);
            log.warn(
                    "未配置会话签名密钥，已生成 {} 并持久化。"
                            + "该文件的丢失或删除会让所有用户需要重新登录；请随数据目录一并备份。"
                            + "如需自行管理密钥，请设置环境变量 HARNESS_SESSION_SECRET",
                    file);
            return fresh;
        } catch (IOException e) {
            throw new IllegalStateException("生成会话签名密钥失败(" + file + "): " + e.getMessage(), e);
        }
    }

    /** 尽量收紧密钥文件权限（POSIX 系统设为仅属主可读写；Windows 等不支持时忽略）。 */
    private static void tightenPermissions(Path file) {
        try {
            boolean posix = file.getFileSystem().supportedFileAttributeViews().contains("posix");
            if (!posix) {
                return;
            }
            Files.setPosixFilePermissions(
                    file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception e) {
            log.debug("收紧密钥文件权限失败（忽略）: {}", e.getMessage());
        }
    }

    /** 密钥文件位置：{@code harness.data-dir} 下的固定文件名；未配置时用用户主目录。 */
    private static Path keyFile(HarnessProperties props) {
        String dir = props.getDataDir();
        Path base = StringUtils.hasText(dir)
                ? Path.of(dir.trim())
                : Path.of(System.getProperty("user.home"), ".deepseek-harness");
        return base.resolve(KEY_FILE_NAME).toAbsolutePath().normalize();
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
