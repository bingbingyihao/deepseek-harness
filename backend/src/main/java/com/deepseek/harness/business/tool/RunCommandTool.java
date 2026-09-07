package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.service.DeepSeekClient;
import com.deepseek.harness.common.EnvGuard;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：在工作区目录内执行 shell 命令。
 *
 * <p>前台执行有超时（默认 30s，最大 120s）与输出上限；对 dev server 等不会结束的常驻命令，
 * 应设置 {@code background=true} 后台运行——命令立即返回进程号，之后用 {@code process_status} /
 * {@code process_stop} 查询与停止，避免前台一直阻塞到超时。输出字节先做编码兜底
 * （Windows 控制台 GBK → UTF-8）再入库/回传。
 */
@Component
public class RunCommandTool implements Tool {

    private static final int DEFAULT_TIMEOUT_SEC = 30;
    private static final int MAX_TIMEOUT_SEC = 120;
    private static final int MAX_OUTPUT_CHARS = 20_000;

    /** 前台命令输出原始字节保留上限（解码前的滚动缓冲，防命令输出把内存写爆）。 */
    private static final int MAX_RAW_BYTES = 256 * 1024;

    private final BackgroundProcessManager backgroundProcessManager;
    private final HarnessProperties harnessProperties;

    public RunCommandTool(BackgroundProcessManager backgroundProcessManager, HarnessProperties harnessProperties) {
        this.backgroundProcessManager = backgroundProcessManager;
        this.harnessProperties = harnessProperties;
    }

    @Override
    public String name() {
        return "run_command";
    }

    @Override
    public String description() {
        return "在工作区根目录执行 shell 命令（如 git status、npm test、mvn compile），返回退出码与输出。"
                + "注意这是真实命令执行，请谨慎使用。若命令是会持续运行不结束的服务/监听类进程（如 dev server、启动后端、tail -f），"
                + "必须把 background 设为 true：命令将以后台方式启动并立即返回进程号、不会阻塞等待，"
                + "之后用 process_status 查询日志与运行状态、用 process_stop 停止。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "command",
                        Map.of("type", "string", "description", "要执行的 shell 命令"),
                        "background",
                        Map.of(
                                "type",
                                "boolean",
                                "description",
                                "是否后台运行（默认 false）：dev server 等常驻不结束的命令必须设为 true，否则会前台阻塞直至超时"),
                        "timeout_seconds",
                        Map.of("type", "integer", "description", "前台执行超时秒数（默认 30，最大 120；background=true 时忽略）")),
                "required",
                java.util.List.of("command"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String command = requireText(args, "command");
        if (command.isBlank()) {
            return ToolResult.error("command 不能为空");
        }
        if (ctx.root() == null) {
            return ToolResult.error("当前会话未绑定工作区目录，无法执行命令");
        }
        boolean background = args != null
                && args.get("background") != null
                && args.get("background").asBoolean(false);
        if (background) {
            return startBackground(command, ctx);
        }
        int timeout = args != null && args.get("timeout_seconds") != null
                ? Math.min(Math.max(args.get("timeout_seconds").asInt(DEFAULT_TIMEOUT_SEC), 1), MAX_TIMEOUT_SEC)
                : DEFAULT_TIMEOUT_SEC;
        return runForeground(command, ctx, timeout);
    }

    /** 后台启动常驻进程：立即返回 pid，不阻塞等待命令结束。 */
    private ToolResult startBackground(String command, ToolContext ctx) {
        try {
            BackgroundProcessManager.Entry entry = backgroundProcessManager.start(command, ctx.root());
            return ToolResult.ok("已在后台启动命令：" + command + "\npid: " + entry.pid() + "\n工作目录: "
                    + ctx.root().toAbsolutePath().normalize()
                    + "\n\n命令已开始执行，输出会持续采集。请调用 process_status(pid=" + entry.pid()
                    + ") 查看运行状态与最新日志（服务就绪可能需要几秒），确认启动成功后继续；"
                    + "如不再需要可调用 process_stop(pid=" + entry.pid() + ") 停止。");
        } catch (IOException e) {
            return ToolResult.error("启动后台命令失败: " + e.getMessage());
        }
    }

    /** 前台执行：等待命令结束（带超时），成功后返回退出码与输出。
     * 会话取消令牌可用时挂接终止进程树的取消任务，让「停止」能立即打断长命令。
     *
     * <p>输出由独立线程在进程运行期间持续抽干（滚动保留尾部 MAX_RAW_BYTES）：
     * 命令的输出超过操作系统管道缓冲时，若不及时读走，子进程会阻塞在 write 上无法结束，
     * 导致大输出命令（npm install / mvn compile / 长 git log 等）被前台超时误杀。
     */
    private ToolResult runForeground(String command, ToolContext ctx, int timeout) {
        String[] cmd = BackgroundProcessManager.isWindows()
                ? new String[] {"cmd", "/c", command}
                : new String[] {"/bin/sh", "-c", command};
        try {
            ProcessBuilder pb =
                    new ProcessBuilder(cmd).directory(ctx.root().toFile()).redirectErrorStream(true);
            // 子进程不继承宿主全部环境变量，只保留白名单（防 DEEPSEEK_API_KEY 等密钥被命令读走）
            EnvGuard.whitelist(pb, harnessProperties.getCommandEnvAllowKeys());
            Process process = pb.start();

            // 边执行边抽干 stdout：进程运行期间持续读走输出，避免管道写满阻塞子进程
            TailBuffer tail = new TailBuffer(MAX_RAW_BYTES);
            Thread drain = new Thread(
                    () -> {
                        try (InputStream in = process.getInputStream()) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                tail.write(buf, 0, n);
                            }
                        } catch (IOException ignored) {
                            // 进程被终止/超时强杀导致的流关闭，属正常收尾
                        }
                    },
                    "cmd-drain-" + process.pid());
            drain.setDaemon(true);
            drain.start();

            DeepSeekClient.CancelToken token = ctx.cancelToken();
            Runnable killTask = null;
            if (token != null) {
                killTask = () -> {
                    BackgroundProcessManager.killTree(process.pid());
                    process.destroyForcibly();
                };
                token.addCancelTask(killTask);
            }
            try {
                boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
                if (token != null && token.isCancelled()) {
                    // 用户点击停止：进程树已被取消任务终止，命令未完整执行
                    return ToolResult.error("命令已被用户中断，已终止：" + command);
                }
                if (!finished) {
                    // 前台超时：连同子进程树一并终止，避免残留进程占用端口/句柄
                    BackgroundProcessManager.killTree(process.pid());
                    process.destroyForcibly();
                    return ToolResult.error("命令执行超时（>" + timeout + "s），已终止：" + command
                            + "\n提示：若该命令是 dev server 等常驻服务，请改用 background=true 后台运行。");
                }
                try {
                    drain.join(2000); // 等读取线程把进程退出前的剩余输出刷完
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                String output = ConsoleCharsets.decode(tail.toByteArray());
                int exit = process.exitValue();
                if (output.length() > MAX_OUTPUT_CHARS) {
                    output = "…（输出过长，仅保留末尾）\n" + output.substring(output.length() - MAX_OUTPUT_CHARS);
                }
                return ToolResult.ok("退出码: " + exit + "\n\n" + (output.isBlank() ? "（无输出）" : output));
            } finally {
                if (token != null && killTask != null) {
                    token.removeCancelTask(killTask);
                }
            }
        } catch (IOException e) {
            return ToolResult.error("启动命令失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("命令执行被中断");
        }
    }

    /**
     * 有界滚动字节缓冲：只保留最近 maxBytes 字节（按整块丢弃最早的块），
     * 供命令输出采集使用，避免超长输出把内存写爆。
     */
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
                // 单次数据即超上限：直接保留其尾部
                chunks.clear();
                byte[] tail = Arrays.copyOfRange(data, off + len - maxBytes, off + len);
                chunks.addLast(tail);
                total = maxBytes;
                return;
            }
            // 丢弃最老的整块直到放得下（块大小 ≤ 8192，略多丢一点可接受）
            while (!chunks.isEmpty() && total + len > maxBytes) {
                total -= chunks.removeFirst().length;
            }
            byte[] copy = Arrays.copyOfRange(data, off, off + len);
            chunks.addLast(copy);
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
