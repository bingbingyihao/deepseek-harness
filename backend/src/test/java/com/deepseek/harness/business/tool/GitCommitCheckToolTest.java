package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 提交检查的真实行为测试（需要本机装有 git，未安装时自动跳过）。
 *
 * <p>这个工具的价值全在「真的把该看的都看了」，因此不能只测到「拼出命令」为止：
 * 这里在临时目录建一个真实 git 仓库，制造「干净 / 有改动 / 有冲突标记 / 有疑似密钥」四种情形，
 * 断言报告确实反映了这些状态。
 */
class GitCommitCheckToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path repo;

    private final GitCommitCheckTool tool = new GitCommitCheckTool(new HarnessProperties());

    private ToolContext ctx() {
        return new ToolContext(repo, 1L, null);
    }

    private boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version")
                    .redirectErrorStream(true)
                    .start();
            return process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** 在临时目录初始化仓库（含一次初始提交，便于产生可比较的改动）。 */
    private void initRepo() throws Exception {
        assumeTrue(gitAvailable(), "本机未安装 git，跳过提交检查的实测");
        git("init", "-q");
        git("config", "user.email", "test@example.com");
        git("config", "user.name", "test");
        Files.writeString(repo.resolve("app.txt"), "line1\nline2\n", StandardCharsets.UTF_8);
        git("add", "app.txt");
        git("commit", "-q", "-m", "init");
    }

    private void git(String... args) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(cmd)
                .directory(repo.toFile())
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "git 命令超时: " + String.join(" ", args));
    }

    @Test
    void 干净工作区报告无需提交() throws Exception {
        initRepo();
        ToolResult result = tool.execute(ctx(), MAPPER.readTree("{}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("## master"), "应展示分支：\n" + result.content());
        assertTrue(result.content().contains("没有待提交的改动"), result.content());
        assertTrue(result.content().contains("无需提交"), result.content());
    }

    @Test
    void 普通改动给出可以提交并建议提交信息() throws Exception {
        initRepo();
        Files.writeString(repo.resolve("app.txt"), "line1\nline2 changed\nline3\n", StandardCharsets.UTF_8);

        ToolResult result = tool.execute(ctx(), MAPPER.readTree("{}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("可以提交"), result.content());
        assertTrue(result.content().contains("app.txt"), result.content());
        assertTrue(result.content().contains("建议的提交信息"), result.content());
        // 不得自行提交
        assertTrue(result.content().contains("不会执行") || result.content().contains("由用户"), result.content());
    }

    @Test
    void 冲突标记与密钥会阻止提交() throws Exception {
        initRepo();
        Files.writeString(
                repo.resolve("app.txt"),
                "line1\n<<<<<<< HEAD\nmine\n=======\ntheirs\n>>>>>>> other\n",
                StandardCharsets.UTF_8);
        Files.writeString(
                repo.resolve("config.properties"), "db.password = \"supersecretvalue123\"\n", StandardCharsets.UTF_8);

        ToolResult result = tool.execute(ctx(), MAPPER.readTree("{}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("不建议现在提交"), result.content());
        assertTrue(result.content().contains("冲突标记残留"), result.content());
        assertTrue(result.content().contains("疑似硬编码密钥"), result.content());
        // 密钥不得原样回显（避免把密钥再次写进对话与日志）
        assertFalse(result.content().contains("supersecretvalue123"), result.content());
    }

    @Test
    void 遗留调试代码被提示但不阻塞() throws Exception {
        initRepo();
        Files.writeString(repo.resolve("app.txt"), "line1\nconsole.log('debug')\nline2\n", StandardCharsets.UTF_8);

        ToolResult result = tool.execute(ctx(), MAPPER.readTree("{}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("遗留调试代码"), result.content());
        // 仅提示、不阻塞提交
        assertTrue(result.content().contains("可以提交"), result.content());
    }

    @Test
    void 越界路径被拒绝() throws Exception {
        initRepo();
        ToolResult result = tool.execute(ctx(), MAPPER.readTree("{\"path\":\"../\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("超出工作区"), result.content());
    }
}
