package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.EnvGuard;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * git 只读命令的共享执行支撑（供 git_status / git_diff / git_log 使用）。
 *
 * <p>为什么不直接用 {@code run_command} 跑 git：这些工具把命令固定为「只读子命令 + 固定安全参数」，
 * 模型无法通过参数注入 {@code git commit}/{@code git push} 等写操作，也不会被 shell 元字符影响。
 *
 * <p>统一行为：
 * <ul>
 *   <li>固定 {@code --no-pager}，避免分页器把进程挂住；
 *   <li>只读子命令白名单（status/diff/log/show/rev-parse/branch/ls-files）；
 *   <li>短超时（默认 15s）与输出上限，超时/异常一律终止进程树；
 *   <li>子进程环境走 {@link EnvGuard} 白名单，防止宿主密钥被命令读走。
 * </ul>
 */
final class GitCommandSupport {

    /** 只读子命令白名单：即使参数被模型控制，也只能执行这些不会改动仓库的子命令。 */
    private static final List<String> READ_ONLY_SUBCOMMANDS =
            List.of("status", "diff", "log", "show", "rev-parse", "branch", "ls-files", "describe");

    private static final int TIMEOUT_SEC = 15;

    private static final int MAX_OUTPUT_CHARS = 20_000;

    private GitCommandSupport() {}

    /** 执行结果。 */
    record Output(boolean ok, String text) {}

    /**
     * 在工作区根目录执行一条只读 git 命令。
     *
     * @param subcommand 子命令（必须在白名单内）
     * @param extraArgs 该子命令的附加参数（由各工具固定构造，不接受模型自由拼接）
     */
    static Output run(ToolContext ctx, HarnessProperties properties, String subcommand, List<String> extraArgs) {
        return run(ctx, properties, subcommand, extraArgs, MAX_OUTPUT_CHARS);
    }

    /**
     * 在工作区根目录执行一条只读 git 命令。
     *
     * @param subcommand 子命令（必须在白名单内）
     * @param extraArgs 该子命令的附加参数（由各工具固定构造，不接受模型自由拼接）
     * @param maxOutputChars 输出字符上限；超出即截断。提交检查需要更大窗口来完整分析 diff，
     *     故单独开放该参数（缺省重载行为不变）
     */
    static Output run(
            ToolContext ctx,
            HarnessProperties properties,
            String subcommand,
            List<String> extraArgs,
            int maxOutputChars) {
        if (!READ_ONLY_SUBCOMMANDS.contains(subcommand)) {
            return new Output(false, "不支持的 git 子命令: " + subcommand);
        }
        Path root = ctx.root();
        if (root == null) {
            return new Output(false, "当前会话未绑定工作区目录，无法执行 git 命令");
        }
        if (!Files.isDirectory(root.resolve(".git")) && !hasGitDirAbove(root)) {
            return new Output(false, "当前工作区不是 git 仓库（未找到 .git 目录）: " + root);
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("--no-pager");
        cmd.add(subcommand);
        cmd.addAll(extraArgs);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true);
            EnvGuard.whitelist(pb, properties == null ? List.of() : properties.getCommandEnvAllowKeys());
            Process process = pb.start();
            StringBuilder out = new StringBuilder();
            Thread drain = new Thread(
                    () -> {
                        try (InputStream in = process.getInputStream()) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                out.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                            }
                        } catch (IOException ignored) {
                            // 进程被终止导致的流关闭属正常收尾
                        }
                    },
                    "git-reader-" + process.pid());
            drain.setDaemon(true);
            drain.start();
            boolean finished = process.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!finished) {
                BackgroundProcessManager.killTree(process.pid());
                process.destroyForcibly();
                return new Output(false, "git " + subcommand + " 执行超时（>" + TIMEOUT_SEC + "s），已终止");
            }
            drain.join(1000);
            int exit = process.exitValue();
            String text = out.toString();
            int limit = maxOutputChars > 0 ? maxOutputChars : MAX_OUTPUT_CHARS;
            if (text.length() > limit) {
                text = text.substring(0, limit) + "\n…（输出过长，已截断）";
            }
            if (exit != 0 && text.isBlank()) {
                return new Output(false, "git " + subcommand + " 退出码 " + exit + "（无输出）");
            }
            if (exit != 0) {
                // 非零退出但有输出（如 diff 在管道被关闭时）：保留输出并标注退出码
                return new Output(true, text + "\n（git 退出码 " + exit + "）");
            }
            return new Output(true, text);
        } catch (IOException e) {
            return new Output(false, "执行 git 失败: " + e.getMessage() + "（请确认已安装 git 并在 PATH 中）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Output(false, "git 命令被中断");
        }
    }

    /** 向上查找 .git（支持工作区是仓库子目录的情形）。 */
    private static boolean hasGitDirAbove(Path root) {
        Path current = root;
        while (current != null) {
            if (Files.isDirectory(current.resolve(".git")) || Files.isRegularFile(current.resolve(".git"))) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }
}
