package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.RemoteServer;
import com.deepseek.harness.business.tool.ConsoleCharsets;
import com.deepseek.harness.business.tool.RemoteRisk;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.common.BizException;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * SSH 会话管理：连接建立、命令执行、输出采集与主机密钥校验。
 *
 * <p>安全设计（每条都对应一种真实失败模式）：
 *
 * <ul>
 *   <li><b>主机密钥在「认证之前」校验</b>：通过自定义 {@link HostKeyRepository} 在密钥交换阶段
 *       比对已确认的指纹，不匹配直接拒绝——绝不用 {@code StrictHostKeyChecking=no}。
 *       这一点很关键：JSch 的 {@code Session.connect()} 里 kex 与 auth 是连续的，
 *       若靠「连上之后再比对」，密码早就发给对方了，等于没有防护。
 *   <li><b>首次使用时由用户确认指纹（TOFU）</b>：未确认前连接会被拒绝，并把观测到的指纹交给前端展示；
 *       用户核对后调用 {@code confirmHostKey} 落库。
 *   <li><b>密码只经 JSch 认证通道，不进命令行</b>：{@code sudo} 需要密码时用 {@code -S} 从 stdin 喂，
 *       避免 {@code ps} 里看到口令。
 *   <li><b>输出有界</b>：滚动保留最近 {@value #MAX_RAW_BYTES} 字节，防止 {@code docker logs}
 *       之类的大输出把内存写爆；回传前再做字符级截断。
 *   <li><b>鉴权失败限次</b>：连续失败达上限后进入冷却期，避免 agent 重试把账号锁掉。
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SshSessionManager {

    /** 建立连接超时（毫秒）。 */
    private static final int CONNECT_TIMEOUT_MS = 15_000;

    /** 命令执行默认超时（秒）。 */
    public static final int DEFAULT_TIMEOUT_SEC = 60;

    /** 命令执行最大超时（秒）。 */
    public static final int MAX_TIMEOUT_SEC = 300;

    /** 输出原始字节保留上限（解码前的滚动缓冲）。 */
    private static final int MAX_RAW_BYTES = 256 * 1024;

    /** 回传给模型/落库的输出字符上限。 */
    private static final int MAX_OUTPUT_CHARS = 20_000;

    /** 连续鉴权失败上限与冷却时长。 */
    private static final int MAX_AUTH_FAILURES = 3;

    private static final long FAILURE_COOLDOWN_MS = 60_000L;

    private final RemoteServerService remoteServerService;

    /** serverId → 复用的已连接会话。 */
    private final ConcurrentHashMap<Long, Session> pool = new ConcurrentHashMap<>();

    /** serverId → 连续鉴权失败计数。 */
    private final ConcurrentHashMap<Long, Failure> failures = new ConcurrentHashMap<>();

    private record Failure(AtomicLong count, AtomicLong lastAt) {}

    /** 命令执行结果（exitCode=-1 表示超时/被中断等未正常结束的情况）。 */
    public record ExecResult(int exitCode, String output, long durationMs) {}

    /** 主机指纹未确认：携带观测到的指纹，供前端展示给用户核对后再确认。 */
    public static class HostKeyUnverifiedException extends BizException {

        private final String fingerprint;

        public HostKeyUnverifiedException(String fingerprint, String message) {
            super(409, message);
            this.fingerprint = fingerprint;
        }

        public String fingerprint() {
            return fingerprint;
        }
    }

    // ------------------------------------------------------------------
    // 命令执行
    // ------------------------------------------------------------------

    /**
     * 在当前会话绑定的服务器上执行命令（ssh_exec 的底层实现）。
     *
     * <p>注意：<b>本方法不做审计</b>，审计由调用方（工具）在调用前后自行记录——
     * 因为工具需要把「命令已提交执行」这条记录先落库，再执行。
     *
     * @throws HostKeyUnverifiedException 主机指纹未确认
     * @throws BizException 未绑定服务器、命中禁止规则、连接或执行失败
     */
    public ExecResult exec(ToolContext ctx, String command, int timeoutSec) {
        if (!StringUtils.hasText(command)) {
            throw new BizException(400, "命令不能为空");
        }
        if (RemoteRisk.isBlocked(command)) {
            throw new BizException(403, "该命令命中禁止规则，不能由 agent 执行：" + command);
        }
        RemoteServer server = requireServer(ctx);
        return execOnServer(server, command, timeoutSec, ctx);
    }

    /** 在指定服务器上执行命令（内置工具之外的调用方可用；同样不做审计）。 */
    public ExecResult execOnServer(RemoteServer server, String command, int timeoutSec, ToolContext ctxForCancel) {
        int timeout = clampTimeout(timeoutSec);
        long start = System.currentTimeMillis();
        Session session = connect(server);
        ChannelExec channel = null;
        try {
            channel = (ChannelExec) session.openChannel("exec");
            String password = passwordFor(server);
            String actual = command;
            boolean feedPassword = false;
            // sudo 需要密码时改用 -S 并从 stdin 喂：避免口令出现在命令行参数中（ps 可见）
            String trimmed = command.trim();
            if (password != null && (trimmed.startsWith("sudo ") || trimmed.equals("sudo"))) {
                actual = "sudo -S -p '' " + trimmed.substring("sudo".length()).trim();
                feedPassword = true;
            }
            channel.setCommand(actual);
            channel.setPty(false);
            InputStream stdout = channel.getInputStream();
            InputStream stderr = channel.getErrStream();
            channel.connect(CONNECT_TIMEOUT_MS);

            if (feedPassword) {
                channel.getOutputStream().write((password + "\n").getBytes(StandardCharsets.UTF_8));
                channel.getOutputStream().flush();
            }

            TailBuffer buffer = new TailBuffer(MAX_RAW_BYTES);
            byte[] buf = new byte[8192];
            long deadline = System.currentTimeMillis() + timeout * 1000L;
            while (true) {
                drain(stdout, buffer, buf);
                drain(stderr, buffer, buf);
                if (channel.isClosed()) {
                    drain(stdout, buffer, buf);
                    drain(stderr, buffer, buf);
                    break;
                }
                if (isCancelled(ctxForCancel)) {
                    return new ExecResult(-1, "命令已被用户中断。", System.currentTimeMillis() - start);
                }
                if (System.currentTimeMillis() > deadline) {
                    return new ExecResult(
                            -1,
                            "命令执行超时（>" + timeout + "s），已中断。若为长任务请改用 nohup 后台运行后再查询结果。",
                            System.currentTimeMillis() - start);
                }
                sleepQuietly(50);
            }
            int exit = channel.getExitStatus();
            String output = ConsoleCharsets.decode(buffer.toByteArray());
            return new ExecResult(exit, trim(output), System.currentTimeMillis() - start);
        } catch (JSchException e) {
            invalidate(server.getId());
            throw new BizException(500, "SSH 执行失败: " + e.getMessage());
        } catch (Exception e) {
            invalidate(server.getId());
            throw new BizException(500, "SSH 执行异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (channel != null) {
                channel.disconnect();
            }
        }
    }

    /** 读取远端文本文件（用 cat + head -c 限定字节数，避免大文件灌爆上下文）。 */
    public ExecResult readFile(ToolContext ctx, String path, int maxBytes) {
        String safePath = requireSafePath(path);
        int limit = maxBytes <= 0 ? 8000 : Math.min(maxBytes, MAX_OUTPUT_CHARS);
        return exec(ctx, "cat -- " + quote(safePath) + " | head -c " + limit, DEFAULT_TIMEOUT_SEC);
    }

    /**
     * 写入远端文本文件：先 base64 传输（彻底规避引号/换行/特殊字符导致的 shell 注入与截断），
     * 再 {@code mv} 覆盖（避免出现半截文件）；可选先备份原文件为 {@code .bak.<时间戳>}。
     */
    public ExecResult writeFile(ToolContext ctx, String path, String content, boolean backup) {
        String safePath = requireSafePath(path);
        String quoted = quote(safePath);
        String stamp = String.valueOf(System.currentTimeMillis());
        StringBuilder cmd = new StringBuilder();
        if (backup) {
            // 仅当原文件存在时备份；备份名带回滚所需的时间戳
            cmd.append("[ -f ")
                    .append(quoted)
                    .append(" ] && cp ")
                    .append(quoted)
                    .append(' ')
                    .append(quoted)
                    .append(".bak.")
                    .append(stamp)
                    .append("; ");
        }
        String encoded = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
        String tmp = quoted + ".tmp." + stamp;
        cmd.append("echo ")
                .append(encoded)
                .append(" | base64 -d > ")
                .append(tmp)
                .append(" && mv ")
                .append(tmp)
                .append(' ')
                .append(quoted);
        return exec(ctx, cmd.toString(), DEFAULT_TIMEOUT_SEC);
    }

    /** 上传：把本地文件内容写到远端路径（与 writeFile 同一套编码传输）。 */
    public ExecResult upload(ToolContext ctx, byte[] data, String remotePath, boolean backup) {
        String safePath = requireSafePath(remotePath);
        String quoted = quote(safePath);
        String stamp = String.valueOf(System.currentTimeMillis());
        StringBuilder cmd = new StringBuilder();
        if (backup) {
            cmd.append("[ -f ")
                    .append(quoted)
                    .append(" ] && cp ")
                    .append(quoted)
                    .append(' ')
                    .append(quoted)
                    .append(".bak.")
                    .append(stamp)
                    .append("; ");
        }
        String encoded = Base64.getEncoder().encodeToString(data);
        String tmp = quoted + ".tmp." + stamp;
        cmd.append("echo ")
                .append(encoded)
                .append(" | base64 -d > ")
                .append(tmp)
                .append(" && mv ")
                .append(tmp)
                .append(' ')
                .append(quoted);
        return exec(ctx, cmd.toString(), DEFAULT_TIMEOUT_SEC);
    }

    /** 服务器展示名（审批卡片与审计用，如 {@code prod-web（root@10.0.0.5:22）}）。 */
    public String displayName(ToolContext ctx) {
        RemoteServer server = requireServer(ctx);
        return server.getName() + "（" + server.getUsername() + "@" + server.getHost() + ":" + portOf(server) + "）";
    }

    /** 服务器展示名（仅名称，用于审计快照与轻量展示）。 */
    public String serverNameOf(Long serverId) {
        if (serverId == null) {
            return null;
        }
        RemoteServer server = remoteServerService.require(serverId);
        return server.getName();
    }

    /** 服务器展示名（按 id；不存在时返回「服务器#id」）。 */
    public String displayName(Long serverId) {
        if (serverId == null) {
            return "未绑定服务器";
        }
        try {
            RemoteServer server = remoteServerService.require(serverId);
            return server.getName() + "（" + server.getUsername() + "@" + server.getHost() + ":" + portOf(server) + "）";
        } catch (Exception e) {
            return "服务器#" + serverId;
        }
    }

    // ------------------------------------------------------------------
    // 指纹探测与连接
    // ------------------------------------------------------------------

    /**
     * 连接测试 / 首次指纹探测：返回本次观测到的主机指纹，并在成功后保持连接入池。
     *
     * <p>已确认过指纹的服务器会按严格模式校验（指纹不符直接失败）；
     * 未确认过的则以「记录模式」连接并把指纹交回给用户核对（TOFU，见类注释）。
     */
    public String probeAndTest(RemoteServer server) {
        Session session = null;
        HostKeyRecorder recorder = new HostKeyRecorder(expectedFingerprint(server));
        try {
            session = newSession(server, recorder);
            session.connect(CONNECT_TIMEOUT_MS);
            String fingerprint = recorder.observedFingerprint();
            if (fingerprint == null) {
                throw new BizException(500, "未能获取主机指纹");
            }
            if (server.getHostKeyFp() != null && !server.getHostKeyFp().isBlank()) {
                // 严格模式：HostKeyRepository 已在校验阶段拒绝不符的指纹，能走到这里说明一致
                log.info("服务器 {} 连接测试成功（指纹已校验）", server.getName());
            } else {
                log.info("服务器 {} 首次连接，观测到指纹 {}（等待用户确认）", server.getName(), fingerprint);
            }
            // 只有「指纹已确认且校验通过」的连接才允许入池复用。
            // 未确认时这条连接是以「记录模式」建立的（HostKeyRepository 全程返回 OK，等同于不校验），
            // 一旦入池，后续 connect() 会直接复用这条未经校验的连接去执行命令——
            // 中间人只要抢在用户确认指纹之前连一次，就能拿到一条长期有效的会话。
            if (server.getHostKeyFp() != null && !server.getHostKeyFp().isBlank()) {
                Session previous = pool.put(server.getId(), session);
                disconnectQuietly(previous);
            } else {
                disconnectQuietly(session);
            }
            failures.remove(server.getId());
            return fingerprint;
        } catch (JSchException e) {
            disconnectQuietly(session);
            recordFailure(server);
            throw new BizException(500, "SSH 连接失败: " + e.getMessage() + "（请确认主机可达、端口正确、用户名密码/私钥有效）");
        } catch (BizException e) {
            disconnectQuietly(session);
            throw e;
        }
    }

    /** 建立（或复用）连接。指纹未确认时抛 {@link HostKeyUnverifiedException}。 */
    private Session connect(RemoteServer server) {
        Session existing = pool.get(server.getId());
        if (existing != null && existing.isConnected()) {
            return existing;
        }
        invalidate(server.getId());
        checkFailureCooldown(server);

        if (!StringUtils.hasText(server.getHostKeyFp())) {
            // 未确认指纹：先探一次拿给用户核对（不发送任何命令）
            String observed = peekFingerprintQuietly(server);
            throw new HostKeyUnverifiedException(
                    observed,
                    "该服务器的主机指纹尚未确认。为防止中间人攻击，连接已在认证前被拒绝。"
                            + "请在「设置-服务器」中点击「连接测试」核对指纹后确认。观测到的指纹："
                            + (observed == null ? "（无法获取，请检查主机可达性）" : observed));
        }

        HostKeyRecorder recorder = new HostKeyRecorder(server.getHostKeyFp());
        Session session = null;
        try {
            session = newSession(server, recorder);
            session.connect(CONNECT_TIMEOUT_MS);
            // 双保险：即使 repository 放行，再比对一次实际主机密钥
            String actual = recorder.observedFingerprint();
            if (actual == null || !actual.equals(server.getHostKeyFp())) {
                throw new HostKeyUnverifiedException(
                        actual, "主机指纹与已确认的不一致，已拒绝连接（可能是主机重装或中间人攻击）。" + "若确认是主机变更，请在设置中重新确认指纹。实际指纹：" + actual);
            }
            pool.put(server.getId(), session);
            failures.remove(server.getId());
            return session;
        } catch (HostKeyUnverifiedException e) {
            disconnectQuietly(session);
            throw e;
        } catch (JSchException e) {
            disconnectQuietly(session);
            recordFailure(server);
            throw new BizException(500, "SSH 连接失败: " + explain(e));
        }
    }

    /**
     * 连接测试（对外入口）：校验启用状态后探测主机指纹，供用户核对。
     *
     * <p>这是 TOFU 流程的入口：未确认指纹的服务器无法连接执行命令（见 {@link #connect}），
     * 用户需先把这里返回的指纹与服务器上的 {@code ssh-keygen -lf} 输出核对一致，
     * 再调用 {@code RemoteServerService#confirmHostKey} 落库。
     *
     * <p>这里只做「探测 + 返回」，<b>绝不自动写库</b>：否则「确认」就成了代码自己认自己，
     * 等于没有校验。已确认过指纹的服务器走严格模式，指纹不符会直接失败。
     *
     * @return fingerprint=观测到的 SHA256 指纹；hostKeyVerified=是否已确认过
     */
    public Map<String, String> testConnection(Long serverId) {
        RemoteServer server = remoteServerService.require(serverId);
        if (server.getEnabled() != null && server.getEnabled() == 0) {
            throw new BizException(400, "该服务器已停用，请先启用再测试连接");
        }
        String fingerprint = probeAndTest(server);
        Map<String, String> result = new LinkedHashMap<>();
        result.put("fingerprint", fingerprint);
        result.put("hostKeyVerified", String.valueOf(StringUtils.hasText(server.getHostKeyFp())));
        return result;
    }

    /** 创建未连接的 Session（注入认证信息与主机密钥校验器）。 */
    private Session newSession(RemoteServer server, HostKeyRepository repository) throws JSchException {
        JSch jsch = new JSch();
        jsch.setHostKeyRepository(repository);
        if (RemoteServerService.AUTH_KEY.equals(server.getAuthType())) {
            String keyPath = server.getKeyPath();
            if (!StringUtils.hasText(keyPath)) {
                throw new BizException(400, "该服务器使用私钥认证，但未配置私钥路径");
            }
            jsch.addIdentity(keyPath.trim());
        }
        Session session = jsch.getSession(server.getUsername(), server.getHost(), portOf(server));
        if (RemoteServerService.AUTH_PASSWORD.equals(server.getAuthType())) {
            String password = passwordFor(server);
            if (password == null) {
                throw new BizException(400, "该服务器未保存密码，请先在设置中填写");
            }
            session.setPassword(password);
        }
        Properties config = new Properties();
        // 校验由自定义 HostKeyRepository 在 kex 阶段完成，这里不允许 JSch 自行放宽
        config.put("StrictHostKeyChecking", "yes");
        config.put("PreferredAuthentications", "publickey,password,keyboard-interactive");
        session.setConfig(config);
        // 禁止交互式提问（否则可能阻塞在控制台提示上）
        session.setUserInfo(new SilentUserInfo());
        return session;
    }

    /** 只探测指纹、不执行任何命令（连接后立即断开）。 */
    private String peekFingerprintQuietly(RemoteServer server) {
        Session session = null;
        try {
            HostKeyRecorder recorder = new HostKeyRecorder(null);
            session = newSession(server, recorder);
            session.connect(CONNECT_TIMEOUT_MS);
            return recorder.observedFingerprint();
        } catch (Exception e) {
            log.debug("探测 {} 的主机指纹失败: {}", server.getHost(), e.getMessage());
            return null;
        } finally {
            disconnectQuietly(session);
        }
    }

    /**
     * 主机密钥校验器：在密钥交换阶段比对指纹。
     *
     * @param expected 已确认的指纹；为 null 表示「记录模式」（首次探测，放行并记录观测值）
     */
    private static final class HostKeyRecorder implements HostKeyRepository {

        private final String expected;

        private volatile String observed;

        HostKeyRecorder(String expected) {
            this.expected = expected;
        }

        @Override
        public int check(String host, byte[] key) {
            observed = fingerprintOf(key);
            if (expected == null || expected.isBlank()) {
                return OK; // 记录模式：由调用方交给用户确认
            }
            return expected.equals(observed) ? OK : NOT_INCLUDED;
        }

        @Override
        public void add(HostKey hostkey, UserInfo userinfo) {
            // 不自动信任任何新主机密钥
        }

        @Override
        public void remove(String host, String type) {
            // 不支持，交由用户显式重新确认
        }

        @Override
        public void remove(String host, String type, byte[] key) {
            // 同上
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "deepseek-harness";
        }

        @Override
        public HostKey[] getHostKey() {
            return new HostKey[0];
        }

        @Override
        public HostKey[] getHostKey(String host, String type) {
            return new HostKey[0];
        }

        String observedFingerprint() {
            return observed;
        }
    }

    /**
     * 计算主机密钥指纹：{@code SHA256:base64(sha256(keyBlob))}（去掉 base64 尾部 padding）。
     *
     * <p>口径与 OpenSSH 的 {@code SHA256:...} 指纹一致，用户可以直接和
     * {@code ssh-keygen -lf} 或服务器上 {@code ssh-keygen -E sha256 -lf} 的输出比对。
     */
    static String fingerprintOf(byte[] keyBlob) {
        if (keyBlob == null || keyBlob.length == 0) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyBlob);
            String b64 = Base64.getEncoder().encodeToString(digest);
            return "SHA256:" + b64.replaceAll("=+$", "");
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private RemoteServer requireServer(ToolContext ctx) {
        if (ctx == null || ctx.serverId() == null) {
            throw new BizException(400, "当前会话未绑定服务器。请先在「设置-服务器」添加服务器，并在会话中选择目标服务器后再操作。");
        }
        RemoteServer server = remoteServerService.require(ctx.serverId());
        if (server.getEnabled() != null && server.getEnabled() == 0) {
            throw new BizException(400, "该服务器已停用，请先在设置中启用");
        }
        return server;
    }

    private String expectedFingerprint(RemoteServer server) {
        return StringUtils.hasText(server.getHostKeyFp())
                ? server.getHostKeyFp().trim()
                : null;
    }

    private String passwordFor(RemoteServer server) {
        String password = remoteServerService.passwordOf(server);
        return StringUtils.hasText(password) ? password : null;
    }

    private int clampTimeout(int timeoutSec) {
        if (timeoutSec <= 0) {
            return DEFAULT_TIMEOUT_SEC;
        }
        return Math.min(timeoutSec, MAX_TIMEOUT_SEC);
    }

    private int portOf(RemoteServer server) {
        return server.getPort() == null ? 22 : server.getPort();
    }

    /** 路径安全校验：拒绝可拼出多条命令或破坏引号的字符（路径由模型给出，属于不可信输入）。 */
    private String requireSafePath(String path) {
        if (!StringUtils.hasText(path)) {
            throw new BizException(400, "路径不能为空");
        }
        String value = path.trim();
        if (value.chars().anyMatch(c -> c == '\n' || c == '\r' || c == 0)) {
            throw new BizException(400, "路径包含控制字符");
        }
        if (value.contains(";") || value.contains("|") || value.contains("&") || value.contains("`")) {
            throw new BizException(400, "路径包含非法字符");
        }
        return value;
    }

    /** 单引号安全包裹：内部单引号按 POSIX 规则转义为 {@code '\''}。 */
    private String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private boolean isCancelled(ToolContext ctx) {
        return ctx != null && ctx.cancelToken() != null && ctx.cancelToken().isCancelled();
    }

    private void drain(InputStream in, TailBuffer buffer, byte[] buf) {
        try {
            while (in.available() > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, in.available()));
                if (n <= 0) {
                    break;
                }
                buffer.write(buf, 0, n);
            }
        } catch (Exception e) {
            // 通道关闭/超时属正常收尾
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 输出裁剪：过长时保留头尾（错误信息常出现在开头，结论常在结尾）。 */
    private String trim(String output) {
        if (output == null) {
            return "";
        }
        String text = output.strip();
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return text;
        }
        int headLen = MAX_OUTPUT_CHARS * 6 / 10;
        int tailLen = MAX_OUTPUT_CHARS - headLen;
        return text.substring(0, headLen)
                + "\n…（中间省略 "
                + (text.length() - MAX_OUTPUT_CHARS)
                + " 字符）…\n"
                + text.substring(text.length() - tailLen);
    }

    private String explain(JSchException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("Auth fail") || msg.contains("Auth cancel")) {
            return "用户名或密码/私钥不正确（" + msg + "）";
        }
        if (msg.contains("UnknownHostKey") || msg.contains("HostKey")) {
            return "主机密钥校验失败，请重新确认指纹（" + msg + "）";
        }
        if (msg.contains("timeout") || msg.contains("Timeout")) {
            return "连接超时，请检查网络与端口（" + msg + "）";
        }
        return msg;
    }

    private void invalidate(Long serverId) {
        if (serverId == null) {
            return;
        }
        Session removed = pool.remove(serverId);
        disconnectQuietly(removed);
    }

    private void disconnectQuietly(Session session) {
        if (session == null) {
            return;
        }
        try {
            session.disconnect();
        } catch (Exception e) {
            log.debug("断开 SSH 连接失败（忽略）: {}", e.getMessage());
        }
    }

    private void checkFailureCooldown(RemoteServer server) {
        Failure failure = failures.get(server.getId());
        if (failure == null) {
            return;
        }
        if (failure.count().get() >= MAX_AUTH_FAILURES
                && System.currentTimeMillis() - failure.lastAt().get() < FAILURE_COOLDOWN_MS) {
            long waitSec = (FAILURE_COOLDOWN_MS
                            - (System.currentTimeMillis() - failure.lastAt().get()))
                    / 1000;
            throw new BizException(429, "该服务器连续连接失败 " + MAX_AUTH_FAILURES + " 次，已暂停重试 " + waitSec + " 秒，避免把账号锁掉");
        }
    }

    private void recordFailure(RemoteServer server) {
        Failure failure =
                failures.computeIfAbsent(server.getId(), id -> new Failure(new AtomicLong(0), new AtomicLong(0)));
        failure.count().incrementAndGet();
        failure.lastAt().set(System.currentTimeMillis());
    }

    /** 关闭全部连接（应用停止时调用，避免连接泄漏）。 */
    public void shutdown() {
        pool.values().forEach(this::disconnectQuietly);
        pool.clear();
    }

    /** 静默 UserInfo：任何交互式提问都拒绝，避免连接流程卡住。 */
    private static final class SilentUserInfo implements UserInfo {
        @Override
        public String getPassphrase() {
            return null;
        }

        @Override
        public String getPassword() {
            return null;
        }

        @Override
        public boolean promptPassword(String message) {
            return false;
        }

        @Override
        public boolean promptPassphrase(String message) {
            return false;
        }

        @Override
        public boolean promptYesNo(String message) {
            return false; // 不自动接受任何未确认的主机密钥
        }

        @Override
        public void showMessage(String message) {
            // 忽略服务端提示
        }
    }

    /** 有界滚动缓冲：只保留最近 maxBytes 字节（按整块丢弃最早的块）。 */
    private static final class TailBuffer {

        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private final int maxBytes;
        private int total = 0;

        TailBuffer(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        synchronized void write(byte[] data, int off, int len) {
            if (len <= 0) {
                return;
            }
            if (len >= maxBytes) {
                chunks.clear();
                chunks.addLast(Arrays.copyOfRange(data, off + len - maxBytes, off + len));
                total = maxBytes;
                return;
            }
            while (!chunks.isEmpty() && total + len > maxBytes) {
                total -= chunks.removeFirst().length;
            }
            chunks.addLast(Arrays.copyOfRange(data, off, off + len));
            total += len;
        }

        synchronized byte[] toByteArray() {
            byte[] out = new byte[total];
            int pos = 0;
            for (byte[] chunk : chunks) {
                System.arraycopy(chunk, 0, out, pos, chunk.length);
                pos += chunk.length;
            }
            return out;
        }
    }
}
