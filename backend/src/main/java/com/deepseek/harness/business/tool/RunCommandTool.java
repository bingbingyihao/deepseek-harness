package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 写操作工具：在工作区目录内执行 shell 命令（有超时与输出上限）。 */
@Component
public class RunCommandTool implements Tool {

    private static final int DEFAULT_TIMEOUT_SEC = 30;
    private static final int MAX_TIMEOUT_SEC = 120;
    private static final int MAX_OUTPUT_CHARS = 20_000;

    @Override
    public String name() {
        return "run_command";
    }

    @Override
    public String description() {
        return "在工作区根目录执行 shell 命令（如 git status、npm test、mvn compile）。" + "返回退出码与输出。注意这是真实命令执行，请谨慎使用。";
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
                        "timeout_seconds",
                        Map.of(
                                "type", "integer",
                                "description", "超时秒数（默认 30，最大 120）")),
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
        int timeout = args != null && args.get("timeout_seconds") != null
                ? Math.min(Math.max(args.get("timeout_seconds").asInt(DEFAULT_TIMEOUT_SEC), 1), MAX_TIMEOUT_SEC)
                : DEFAULT_TIMEOUT_SEC;
        if (ctx.root() == null) {
            return ToolResult.error("当前会话未绑定工作区目录，无法执行命令");
        }
        String[] cmd = isWindows() ? new String[] {"cmd", "/c", command} : new String[] {"/bin/sh", "-c", command};
        try {
            Process process = new ProcessBuilder(cmd)
                    .directory(ctx.root().toFile())
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
            String output;
            if (!finished) {
                process.destroyForcibly();
                return ToolResult.error("命令执行超时（>" + timeout + "s），已终止：" + command);
            }
            output = readOutput(process.getInputStream());
            int exit = process.exitValue();
            if (output.length() > MAX_OUTPUT_CHARS) {
                output = output.substring(0, MAX_OUTPUT_CHARS) + "\n…（输出过长，已截断）";
            }
            return ToolResult.ok("退出码: " + exit + "\n\n" + (output.isBlank() ? "（无输出）" : output));
        } catch (IOException e) {
            return ToolResult.error("启动命令失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("命令执行被中断");
        }
    }

    private String readOutput(InputStream in) throws IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
