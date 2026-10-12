package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.service.DeepSeekClient;
import com.deepseek.harness.common.EnvGuard;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 单元测试 / 功能测试的共享执行内核。
 *
 * <p>为什么单独抽一层（而不是让模型自己拼 {@code run_command}）：
 * <ul>
 *   <li><b>栈识别</b>：按工作区实际文件判断该跑什么（Maven/Gradle/npm/pnpm/yarn/pytest/go/cargo/dotnet），
 *       模型不必先探索一轮构建文件，也降低了「猜错命令空跑一场」的概率；</li>
 *   <li><b>多条命令顺序执行</b>：功能测试往往要连打好几个接口/脚本，一次调用串行跑完并汇总，
 *       避免模型反复往返、也避免中途漏跑；</li>
 *   <li><b>超时与输出收敛</b>：统一超时（防止挂死）、统一输出上限（防止把整份测试日志灌进上下文）、
 *       统一编码兜底（Windows 控制台 GBK）；</li>
 *   <li><b>安全一致</b>：与 {@code run_command} 同样的环境变量白名单与进程树终止策略，
 *       不因为「换个工具」就放宽边界。</li>
 * </ul>
 */
final class TestCommandSupport {

    /** 单条命令默认超时（测试常常较慢，比 run_command 的 30s 放宽）。 */
    static final int DEFAULT_TIMEOUT_SEC = 300;

    /** 单条命令超时上限。 */
    static final int MAX_TIMEOUT_SEC = 1800;

    /** 单条命令回传给模型的输出字符上限。 */
    private static final int MAX_OUTPUT_CHARS = 20_000;

    /** 原始输出保留上限（解码前的滚动缓冲）。 */
    private static final int MAX_RAW_BYTES = 512 * 1024;

    /** 单次调用最多执行的命令条数（避免一次灌进几百条命令）。 */
    static final int MAX_COMMANDS = 10;

    private TestCommandSupport() {}

    /** 一条命令的执行结果。 */
    record CommandResult(String command, int exitCode, String output, boolean timedOut, long elapsedMs) {

        boolean ok() {
            return !timedOut && exitCode == 0;
        }
    }

    /** 识别到的项目类型与建议命令。 */
    record Detected(String stack, String command, String note) {}

    /**
     * 按工作区实际文件识别技术栈与测试命令（找不到时 command 为 null）。
     *
     * @param kind {@code unit} 单元测试 / {@code functional} 功能测试
     */
    static Detected detect(Path root, String kind) {
        if (root == null || !Files.isDirectory(root)) {
            return new Detected(null, null, "当前会话未绑定工作区目录，无法识别项目类型");
        }
        boolean functional = "functional".equals(kind);
        boolean windows = BackgroundProcessManager.isWindows();

        // Maven
        if (Files.isRegularFile(root.resolve("pom.xml"))) {
            if (functional) {
                return new Detected(
                        "Maven",
                        null,
                        "Maven 项目没有通用的功能测试命令：请用 command 显式给出功能验证命令"
                                + "（如起服务后 curl 打接口、或 mvn -Dtest=XxxIT test）；"
                                + "需要先起服务时用 run_command(background=true)");
            }
            return new Detected("Maven", "mvn" + (windows ? ".cmd" : "") + " test", "如需只跑某个测试类可传 -Dtest=类名");
        }
        // Gradle
        if (Files.isRegularFile(root.resolve("build.gradle"))
                || Files.isRegularFile(root.resolve("build.gradle.kts"))) {
            if (functional && !hasTask(root, "integrationTest")) {
                return new Detected(
                        "Gradle",
                        null,
                        "Gradle 项目没有通用的功能测试任务：请用 command 显式给出功能验证命令"
                                + "（如 ./gradlew integrationTest，或起服务后用 curl 验证接口）");
            }
            String task = functional ? "integrationTest" : "test";
            return new Detected("Gradle", gradlew(root, windows) + " " + task, "可加 --tests 限定类名");
        }
        // 前端 / Node
        Path packageJson = root.resolve("package.json");
        if (Files.isRegularFile(packageJson)) {
            String script = functional ? "test:e2e" : "test";
            if (hasNpmScript(packageJson, script)) {
                return new Detected(
                        "Node/npm", packageManager(root, windows) + " run " + script, "来自 package.json 的 scripts");
            }
            if (functional && hasNpmScript(packageJson, "e2e")) {
                return new Detected(
                        "Node/npm", packageManager(root, windows) + " run e2e", "来自 package.json 的 scripts");
            }
            if (!functional && hasNpmScript(packageJson, "test:unit")) {
                return new Detected(
                        "Node/npm", packageManager(root, windows) + " run test:unit", "来自 package.json 的 scripts");
            }
            return new Detected(
                    "Node/npm",
                    null,
                    "package.json 中没有 " + (functional ? "test:e2e / e2e" : "test / test:unit") + " 脚本："
                            + "请用 command 显式指定命令（如 " + packageManager(root, windows) + " run <script>）");
        }
        // Python
        if (Files.isRegularFile(root.resolve("pytest.ini"))
                || Files.isRegularFile(root.resolve("pyproject.toml"))
                || Files.isRegularFile(root.resolve("tox.ini"))
                || Files.isRegularFile(root.resolve("tests"))) {
            return new Detected("Python", "pytest" + (functional ? " -m e2e" : ""), "需已安装 pytest；功能测试建议用 -m 标记筛选");
        }
        // Go
        if (Files.isRegularFile(root.resolve("go.mod"))) {
            return new Detected("Go", "go test ./..." + (functional ? " -run Integration" : ""), "功能性用例可用 -run 筛选");
        }
        // Rust
        if (Files.isRegularFile(root.resolve("Cargo.toml"))) {
            return new Detected("Rust", "cargo test" + (functional ? " --test integration" : ""), null);
        }
        // .NET
        if (anyFile(root, ".sln", ".csproj")) {
            return new Detected(".NET", "dotnet test", null);
        }
        return new Detected(
                null,
                null,
                "未能自动识别项目类型（未找到 pom.xml / build.gradle / package.json / go.mod / Cargo.toml 等）："
                        + "请用 command 参数显式给出测试命令");
    }

    /** Gradle：优先用项目自带 wrapper。 */
    private static String gradlew(Path root, boolean windows) {
        if (Files.isRegularFile(root.resolve(windows ? "gradlew.bat" : "gradlew"))) {
            return windows ? "gradlew.bat" : "./gradlew";
        }
        return "gradle";
    }

    /** npm / pnpm / yarn：按 lock 文件推断。 */
    private static String packageManager(Path root, boolean windows) {
        if (Files.isRegularFile(root.resolve("pnpm-lock.yaml"))) {
            return "pnpm";
        }
        if (Files.isRegularFile(root.resolve("yarn.lock"))) {
            return "yarn";
        }
        return "npm";
    }

    /** package.json 是否声明了该 script（粗粒度解析，避免引入 JSON 依赖）。 */
    private static boolean hasNpmScript(Path packageJson, String script) {
        try {
            String text = Files.readString(packageJson, StandardCharsets.UTF_8);
            int scriptsIdx = text.indexOf("\"scripts\"");
            if (scriptsIdx < 0) {
                return false;
            }
            return text.indexOf("\"" + script + "\"", scriptsIdx) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** 目录内是否存在指定后缀的文件。 */
    private static boolean anyFile(Path root, String... suffixes) {
        try (var stream = Files.list(root)) {
            return stream.anyMatch(p -> {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return Arrays.stream(suffixes).anyMatch(name::endsWith);
            });
        } catch (IOException e) {
            return false;
        }
    }

    /** 构建脚本里是否声明了某个任务/gradle 任务（粗粒度文本匹配，避免引入解析依赖）。 */
    private static boolean hasTask(Path root, String task) {
        for (String name : List.of("build.gradle", "build.gradle.kts")) {
            Path file = root.resolve(name);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                if (Files.readString(file, StandardCharsets.UTF_8).contains(task)) {
                    return true;
                }
            } catch (IOException ignored) {
                // 读不到即认为未声明
            }
        }
        return false;
    }

    /**
     * 在工作区根目录顺序执行命令。
     *
     * <p>任一条命令失败不会中断后续命令（功能测试常常需要「尽量都跑一遍」再统一判断），
     * 由调用方按 {@link CommandResult#ok()} 汇总结论。
     */
    static List<CommandResult> runAll(
            List<String> commands, ToolContext ctx, HarnessProperties properties, int timeoutSeconds) {
        List<CommandResult> results = new ArrayList<>();
        for (String command : commands) {
            results.add(run(command, ctx, properties, timeoutSeconds));
        }
        return results;
    }

    /** 执行单条命令（前台、带超时；会话取消时终止进程树）。 */
    static CommandResult run(String command, ToolContext ctx, HarnessProperties properties, int timeoutSeconds) {
        long start = System.currentTimeMillis();
        if (ctx.root() == null) {
            return new CommandResult(command, -1, "当前会话未绑定工作区目录，无法执行命令", false, 0);
        }
        String[] cmd = BackgroundProcessManager.isWindows()
                ? new String[] {"cmd", "/c", command}
                : new String[] {"/bin/sh", "-c", command};
        try {
            ProcessBuilder pb =
                    new ProcessBuilder(cmd).directory(ctx.root().toFile()).redirectErrorStream(true);
            EnvGuard.whitelist(pb, properties == null ? List.of() : properties.getCommandEnvAllowKeys());
            Process process = pb.start();

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            Thread drain = new Thread(
                    () -> {
                        try (InputStream in = process.getInputStream()) {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                synchronized (buffer) {
                                    // 只保留前 MAX_RAW_BYTES 字节（测试输出通常问题在前半段，且要防止内存写爆）
                                    if (buffer.size() < MAX_RAW_BYTES) {
                                        buffer.write(buf, 0, Math.min(n, MAX_RAW_BYTES - buffer.size()));
                                    }
                                }
                            }
                        } catch (IOException ignored) {
                            // 进程被终止导致的流关闭属正常收尾
                        }
                    },
                    "test-drain-" + process.pid());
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
                boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
                if (token != null && token.isCancelled()) {
                    return new CommandResult(command, -1, "命令已被用户中断（未完成）", false, System.currentTimeMillis() - start);
                }
                if (!finished) {
                    BackgroundProcessManager.killTree(process.pid());
                    process.destroyForcibly();
                    return new CommandResult(
                            command,
                            -1,
                            "命令执行超时（>" + timeoutSeconds + "s），已终止。如测试确实很慢，可调大 timeout_seconds",
                            true,
                            System.currentTimeMillis() - start);
                }
                drain.join(2000);
                byte[] raw;
                synchronized (buffer) {
                    raw = buffer.toByteArray();
                }
                String output = ConsoleCharsets.decode(raw);
                int exit = process.exitValue();
                if (output.length() > MAX_OUTPUT_CHARS) {
                    // 测试失败信息常在尾部（汇总行），故保留末尾
                    output = "…（输出过长，仅保留末尾）\n" + output.substring(output.length() - MAX_OUTPUT_CHARS);
                }
                return new CommandResult(command, exit, output, false, System.currentTimeMillis() - start);
            } finally {
                if (token != null && killTask != null) {
                    token.removeCancelTask(killTask);
                }
            }
        } catch (IOException e) {
            return new CommandResult(
                    command, -1, "启动命令失败: " + e.getMessage(), false, System.currentTimeMillis() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(command, -1, "命令执行被中断", false, System.currentTimeMillis() - start);
        }
    }

    /** 汇总多条命令结果（供工具输出）。 */
    static String summarize(List<CommandResult> results) {
        long ok = results.stream().filter(CommandResult::ok).count();
        StringBuilder sb = new StringBuilder();
        sb.append("执行汇总：").append(ok).append("/").append(results.size()).append(" 条命令成功\n\n");
        int index = 0;
        for (CommandResult result : results) {
            index++;
            sb.append("### [")
                    .append(index)
                    .append("] ")
                    .append(result.command())
                    .append("\n");
            sb.append("- 状态：")
                    .append(
                            result.timedOut()
                                    ? "超时"
                                    : (result.exitCode() == 0 ? "通过" : "失败（退出码 " + result.exitCode() + "）"))
                    .append("｜耗时 ")
                    .append(String.format("%.1fs", result.elapsedMs() / 1000.0))
                    .append("\n");
            String output = result.output();
            sb.append("- 输出：\n```\n")
                    .append(output == null || output.isBlank() ? "（无输出）" : output.stripTrailing())
                    .append("\n```\n\n");
        }
        return sb.toString();
    }

    /** 汇总结果的机器可读形态（供需要时进一步处理）。 */
    static Map<String, Object> toMap(List<CommandResult> results) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", results.size());
        map.put("passed", results.stream().filter(CommandResult::ok).count());
        map.put("failed", results.stream().filter(r -> !r.ok() && !r.timedOut()).count());
        map.put("timedOut", results.stream().filter(CommandResult::timedOut).count());
        return map;
    }
}
