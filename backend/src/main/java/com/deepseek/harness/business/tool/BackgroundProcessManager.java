package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.EnvGuard;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 后台进程管理：供 {@code run_command(background=true)} 启动不随对话结束的常驻进程
 * （如 dev server、后端服务），进程输出由守护线程持续采集（按字节滚动保留最近一段），
 * 退出后记录退出码。由 {@code process_status} / {@code process_stop} 工具查询与停止。
 *
 * <p>进程按启动它的工作区根目录隔离：只有同一工作区下的会话才能查看/停止该工作区启动的进程。
 *
 * <p>生命周期收敛：
 * <ul>
 *   <li>单工作区后台进程数设上限（{@link #MAX_PER_WORKSPACE}），防止失控占用资源；
 *   <li>已退出进程的登记保留一小段便于查询退出码，随后由清理逻辑移除；
 *   <li>JVM 退出（{@code @PreDestroy}）时统一终止全部进程树，避免 Server 模式下重启后残留孤儿进程。
 * </ul>
 */
@Slf4j
@Component
public class BackgroundProcessManager {

    /** 每个进程最多保留的输出字节数（超出丢弃开头）。 */
    private static final int MAX_LOG_BYTES = 64 * 1024;
    /** 单次返回给模型的最多日志字符数。 */
    private static final int MAX_TAIL_CHARS = 12_000;
    /** 同一工作区允许登记的后台进程上限（含已退出未清理项）。 */
    private static final int MAX_PER_WORKSPACE = 20;
    /** 已退出进程登记保留时长（毫秒），超过即从登记表移除（输出缓冲随之释放）。 */
    private static final long EXITED_KEEP_MS = 10 * 60 * 1000L;

    private final Map<Long, Entry> byPid = new ConcurrentHashMap<>();

    private final HarnessProperties harnessProperties;

    public BackgroundProcessManager(HarnessProperties harnessProperties) {
        this.harnessProperties = harnessProperties;
    }

    /** 一个后台进程的运行信息与滚动输出。 */
    public static final class Entry {

        private final Process process;
        private final long pid;
        private final String command;
        private final String root;
        private final long startMillis;
        private final ByteArrayOutputStream log = new ByteArrayOutputStream();
        private volatile boolean running = true;
        private volatile int exitCode = -1;
        /**
         * 进程退出时刻（毫秒）；运行中为 0。
         *
         * <p>清理必须以「退出时刻」而非「启动时刻」为基准：用 startMillis 判断会让刚退出但
         * 启动已久的进程被立刻清掉，同时让登记永远不会因为「退出后已过很久」而释放。
         */
        private volatile long exitMillis = 0;

        private Entry(Process process, String command, String root) {
            this.process = process;
            this.pid = process.pid();
            this.command = command;
            this.root = root;
            this.startMillis = System.currentTimeMillis();
        }

        public long pid() {
            return pid;
        }

        public String command() {
            return command;
        }

        public String root() {
            return root;
        }

        public boolean running() {
            return running;
        }

        public int exitCode() {
            return exitCode;
        }

        public long uptimeSeconds() {
            return (System.currentTimeMillis() - startMillis) / 1000;
        }

        /** 进程退出时刻（毫秒）；仍在运行时返回 0。 */
        public long exitMillis() {
            return exitMillis;
        }

        synchronized void append(byte[] data, int len) {
            log.write(data, 0, len);
            if (log.size() > MAX_LOG_BYTES) {
                byte[] cur = log.toByteArray();
                log.reset();
                log.write(cur, cur.length - MAX_LOG_BYTES, MAX_LOG_BYTES);
            }
        }

        synchronized byte[] snapshot() {
            return log.toByteArray();
        }

        void exited(int code) {
            exitCode = code;
            exitMillis = System.currentTimeMillis();
            running = false;
        }
    }

    /** 在工作区目录下后台启动命令，立即返回（不阻塞等待命令结束）。 */
    public Entry start(String command, Path root) throws IOException {
        purgeExitedEntries();
        if (list(root).size() >= MAX_PER_WORKSPACE) {
            throw new IOException(
                    "该工作区后台进程数已达上限（" + MAX_PER_WORKSPACE + "），请先调用 process_status/process_stop 查看并清理后再启动");
        }
        String[] cmd = shellCommand(command);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true);
        // 子进程不继承宿主全部环境变量，只保留白名单（防 DEEPSEEK_API_KEY 等密钥被命令读走）
        EnvGuard.whitelist(pb, harnessProperties.getCommandEnvAllowKeys());
        Process process = pb.start();
        Entry entry =
                new Entry(process, command, root.toAbsolutePath().normalize().toString());
        byPid.put(entry.pid(), entry);
        Thread reader = new Thread(() -> pump(entry, process), "bg-process-" + entry.pid());
        reader.setDaemon(true);
        reader.start();
        return entry;
    }

    /** 按 pid 查找后台进程；仅当属于同一工作区时才返回，否则返回 null。 */
    public Entry find(Long pid, Path root) {
        if (pid == null || root == null) {
            return null;
        }
        Entry entry = byPid.get(pid);
        if (entry == null) {
            return null;
        }
        return root.toAbsolutePath().normalize().toString().equals(entry.root()) ? entry : null;
    }

    /**
     * 列出某工作区下的全部后台进程（按 pid 升序）。
     *
     * <p>查询入口顺带清理一次已退出的过期登记：{@code purgeExitedEntries} 若只挂在
     * {@code start()} 上，用户在「跑完一批进程就不再启动」的常见场景下永远等不到清理，
     * 已退出的登记（每个最多 64KB 输出缓冲）会一直占着 {@link #MAX_PER_WORKSPACE} 名额。
     * 查询是天然的低频时机，放在这里清理既及时又不额外开销。
     */
    public List<Entry> list(Path root) {
        if (root == null) {
            return List.of();
        }
        purgeExitedEntries();
        String base = root.toAbsolutePath().normalize().toString();
        List<Entry> out = new ArrayList<>();
        for (Entry e : byPid.values()) {
            if (base.equals(e.root())) {
                out.add(e);
            }
        }
        out.sort(Comparator.comparingLong(Entry::pid));
        return out;
    }

    /** 停止进程（连同其子进程树），并从登记表中移除。 */
    public void stop(Entry entry) {
        killTree(entry.pid());
        entry.process.destroyForcibly();
        byPid.remove(entry.pid());
    }

    /**
     * 应用退出前统一终止全部后台进程（连同子进程树），
     * 避免 Server 模式（无桌面端 taskkill 兜底）下 JVM 停止后残留孤儿进程。
     */
    @PreDestroy
    public void shutdownAll() {
        if (byPid.isEmpty()) {
            return;
        }
        log.info("JVM 退出：正在终止 {} 个后台进程", byPid.size());
        for (Entry entry : new ArrayList<>(byPid.values())) {
            try {
                killTree(entry.pid());
                entry.process.destroyForcibly();
            } catch (Exception e) {
                log.warn("终止后台进程 pid={} 失败: {}", entry.pid(), e.getMessage());
            }
        }
        byPid.clear();
    }
    /**
     * 清理已退出且登记超时的进程，释放其输出缓冲。
     *
     * <p>以 {@code exitMillis}（真正退出时刻）为基准，而不是 {@code startMillis}：
     * 后者衡量的是「这个进程启动了多久」，与「退出后保留了多久」无关——用它判断会
     * 让启动时间早、刚退出的进程立刻被清掉（用户查不到退出码），又让退出已久、
     * 启动也久的登记长期占着名额。
     */
    public void purgeExitedEntries() {
        long cutoff = System.currentTimeMillis() - EXITED_KEEP_MS;
        for (Entry entry : new ArrayList<>(byPid.values())) {
            if (!entry.running() && entry.exitMillis() > 0 && entry.exitMillis() < cutoff) {
                byPid.remove(entry.pid());
            }
        }
    }

    /** 生成单个进程的状态与日志文本（供 process_status 使用）。 */
    public String describe(Entry e) {
        StringBuilder sb = new StringBuilder();
        sb.append("pid: ").append(e.pid()).append("\n");
        sb.append("命令: ").append(e.command()).append("\n");
        sb.append("状态: ")
                .append(e.running() ? "运行中（已启动 " + uptime(e) + "）" : "已退出（退出码 " + e.exitCode() + "）")
                .append("\n");
        if (e.running()) {
            sb.append("提示: 服务可能需数秒就绪，可稍后再次调用 process_status 查看最新日志。\n");
        }
        String tail = ConsoleCharsets.decode(e.snapshot());
        if (tail.length() > MAX_TAIL_CHARS) {
            tail = "…（日志较长，仅显示末尾 " + MAX_TAIL_CHARS + " 字符）\n" + tail.substring(tail.length() - MAX_TAIL_CHARS);
        }
        sb.append("最新输出:\n").append(tail.isBlank() ? "（暂无输出）" : tail);
        return sb.toString();
    }

    /** 生成某工作区全部后台进程的清单文本（供 process_status 无 pid 时使用）。 */
    public String listText(Path root) {
        List<Entry> entries = list(root);
        if (entries.isEmpty()) {
            return "当前工作区没有后台进程。需要后台运行常驻服务时，请使用 run_command 并把 background 设为 true。";
        }
        StringBuilder sb = new StringBuilder("当前工作区共有 " + entries.size() + " 个后台进程：\n");
        for (Entry e : entries) {
            sb.append("• pid=")
                    .append(e.pid())
                    .append(' ')
                    .append(e.command())
                    .append("  [")
                    .append(e.running() ? "运行中 " + uptime(e) : "已退出（退出码 " + e.exitCode() + "）")
                    .append("]\n");
        }
        sb.append("\n查看某个进程的状态与日志请调用 process_status(pid=...)。");
        return sb.toString();
    }

    /**
     * 终止进程树：Windows 用 taskkill /T /F 连同子进程一并结束，Unix 递归终止全部后代。
     *
     * <p>Unix 侧必须显式遍历 {@link ProcessHandle#descendants()}：只 destroy 父进程时，
     * {@code sh -c "npm run dev"} 派生的 node 之类子进程会变成孤儿继续跑，
     * 端口与句柄不会释放，下次启动直接 EADDRINUSE。
     */
    public static void killTree(long pid) {
        if (isWindows()) {
            try {
                new ProcessBuilder("taskkill", "/PID", String.valueOf(pid), "/T", "/F")
                        .redirectErrorStream(true)
                        .start()
                        .waitFor(5, TimeUnit.SECONDS);
            } catch (IOException | InterruptedException ignored) {
                // 进程可能已自行退出
            }
            return;
        }
        ProcessHandle.of(pid).ifPresent(handle -> {
            // 先取快照再逐个终止：descendants() 是流，边终止边遍历结果不确定
            List<ProcessHandle> tree = handle.descendants().toList();
            tree.forEach(ProcessHandle::destroy);
            handle.destroy();
            // 宽限期后强杀仍然存活者
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            for (ProcessHandle child : tree) {
                if (child.isAlive()) {
                    child.destroyForcibly();
                }
            }
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
        });
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String[] shellCommand(String command) {
        return isWindows() ? new String[] {"cmd", "/c", command} : new String[] {"/bin/sh", "-c", command};
    }

    private static String uptime(Entry e) {
        long s = e.uptimeSeconds();
        if (s < 60) {
            return s + " 秒";
        }
        if (s < 3600) {
            return (s / 60) + " 分 " + (s % 60) + " 秒";
        }
        return (s / 3600) + " 小时 " + ((s % 3600) / 60) + " 分";
    }

    private static void pump(Entry entry, Process process) {
        try (InputStream in = process.getInputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                entry.append(buf, n);
            }
        } catch (IOException ignored) {
            // 进程被强制终止导致的流关闭，忽略
        }
        int code;
        try {
            code = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            code = -1;
        }
        entry.exited(code);
    }
}
