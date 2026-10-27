package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 本地凭证加密服务（AES-256-GCM）：服务器密码等敏感字段入库前加密，出库后仅在内存中解密。
 *
 * <p>设计要点：
 *
 * <ul>
 *   <li><b>主密钥不落库</b>：优先取 {@code harness.crypto-key}（环境变量 {@code HARNESS_SECRET_KEY}），
 *       未配置时在数据目录生成随机密钥文件（首次启动）。数据库被整体导出/备份时，密文无法单独还原。
 *   <li><b>密钥文件读取失败一律抛异常</b>，绝不「重新生成一把新的」——否则已存的密码会静默变得无法解密。
 *   <li>密文自带版本前缀（{@code v1:}），便于将来换算法时平滑迁移。
 *   <li>每次加密使用独立随机 IV，密文格式为 {@code v1:base64(iv || ciphertext || tag)}。
 * </ul>
 *
 * <p>注意：本服务只负责「静态存储加密」，不改变「密码永不下发给模型」这条更重要的约束
 * （见 {@code RemoteServerService.toVO} 只回 {@code passwordConfigured}）。
 */
@Slf4j
@Service
public class CryptoService {

    /** 密文格式版本前缀（换算法时递增，{@link #decrypt} 按前缀分派）。 */
    private static final String VERSION = "v1";

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String KEY_FILE_NAME = ".secret.key";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public CryptoService(HarnessProperties props) {
        this.key = new SecretKeySpec(resolveKey(props), ALGORITHM);
    }

    /** 加密明文；空白输入返回空串（表示「未设置」，与「加密后的空」区分开）。 */
    public String encrypt(String plain) {
        if (!StringUtils.hasText(plain)) {
            return "";
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(cipherText, 0, out, iv.length, cipherText.length);
            return VERSION + ":" + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            // 不把明文带进异常信息（会进日志）
            throw new BizException(500, "凭证加密失败: " + e.getClass().getSimpleName());
        }
    }

    /** 解密密文；空白输入返回空串。格式非法或密钥不匹配时抛业务异常（fail-closed）。 */
    public String decrypt(String stored) {
        if (!StringUtils.hasText(stored)) {
            return "";
        }
        String value = stored.trim();
        if (!value.startsWith(VERSION + ":")) {
            // 历史明文或脏数据：明确报错而不是当明文用，避免「以为加密了其实没有」
            throw new BizException(500, "凭证格式无法识别（缺少版本前缀），请重新保存该服务器的密码");
        }
        try {
            byte[] raw = Base64.getDecoder().decode(value.substring(VERSION.length() + 1));
            if (raw.length <= IV_BYTES) {
                throw new IllegalArgumentException("密文长度异常");
            }
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(raw, 0, iv, 0, IV_BYTES);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new BizException(500, "凭证解密失败（主密钥可能已变更）：" + e.getClass().getSimpleName() + "，请重新保存该服务器的密码");
        }
    }

    /** 是否已是本格式密文（供迁移/校验判断）。 */
    public boolean isEncrypted(String stored) {
        return StringUtils.hasText(stored) && stored.trim().startsWith(VERSION + ":");
    }

    /** 解析主密钥：配置项优先（SHA-256 派生定长），否则用数据目录的密钥文件。 */
    private static byte[] resolveKey(HarnessProperties props) {
        String configured = props.getCryptoKey();
        if (StringUtils.hasText(configured)) {
            return sha256(configured.trim().getBytes(StandardCharsets.UTF_8));
        }
        Path file = keyFile(props);
        if (Files.exists(file)) {
            // 已存在的密钥必须能正确读出：解析失败不重新生成，否则历史密文永久失效
            try {
                byte[] raw = Base64.getDecoder()
                        .decode(Files.readString(file, StandardCharsets.UTF_8).trim());
                if (raw.length != KEY_BYTES) {
                    throw new IOException("密钥长度应为 " + KEY_BYTES + " 字节，实际 " + raw.length);
                }
                return raw;
            } catch (Exception e) {
                throw new IllegalStateException(
                        "读取凭证加密密钥失败(" + file + "): " + e.getMessage() + "；请修复或删除该文件后重新保存所有服务器密码", e);
            }
        }
        return generateKeyFile(file);
    }

    /** 首次启动生成随机主密钥并落盘（目录不在库内，随数据目录一起备份）。 */
    private static byte[] generateKeyFile(Path file) {
        try {
            byte[] fresh = new byte[KEY_BYTES];
            RANDOM.nextBytes(fresh);
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, Base64.getEncoder().encodeToString(fresh), StandardCharsets.UTF_8);
            tightenPermissions(file);
            log.info("已生成凭证加密主密钥 {}（请随数据目录一并备份；丢失后已保存的服务器密码将无法解密）", file);
            return fresh;
        } catch (IOException e) {
            throw new IllegalStateException("生成凭证加密密钥失败(" + file + "): " + e.getMessage(), e);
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
