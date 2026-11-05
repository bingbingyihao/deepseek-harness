package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.VersionControlProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 对话级版本管理的行为契约测试（真实调用 git，不 mock）。
 *
 * <p>覆盖四个关键点：
 * <ol>
 *   <li>首次对话前会 {@code git init} 并打出基线快照，且<b>工作区里不出现 .git</b>；
 *   <li>文件变更后能提交快照，并能拿到文件的「前后全文」；
 *   <li>没有变更时不产生空提交；
 *   <li>关掉开关 / git 不可用 / 工作区非法时全链路安静跳过，不抛异常。
 * </ol>
 */
class VersionControlServiceTest {

    private static final String GIT_FILE_PROBE = "hello";

    private VersionControlService service(Path baseDir, boolean enabled) {
        HarnessProperties harness = new HarnessProperties();
        harness.setDataDir(baseDir.getParent().resolve("data").toString());
        VersionControlProperties props = new VersionControlProperties();
        props.setEnabled(enabled);
        props.setDir(baseDir.toString());
        props.setTimeoutSeconds(30);
        return new VersionControlService(harness, props);
    }

    /** 环境里没有 git 时跳过：本测试的价值在于真的跑一遍 git 流程。 */
    private boolean gitUsable(VersionControlService service) {
        return service.gitAvailable();
    }

    @Test
    @DisplayName("首轮对话会初始化独立仓库并打基线快照，工作区里不出现 .git")
    void 首轮对话初始化基线且不污染工作区(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), GIT_FILE_PROBE, StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        service.beginTurn(1L, workspace.toString());

        // 关键契约：仓库数据落在配置的目录下，工作区里一个字节都不多出来
        assertFalse(Files.exists(workspace.resolve(".git")), "不允许在工作区里创建 .git");
        assertTrue(Files.isDirectory(temp.resolve("vc")), "版本仓库应建在配置的目录下");
        var status = service.status(workspace.toString());
        assertEquals(true, status.get("installed"));
        assertEquals(1, status.get("commitCount"), "首轮应产生一次基线快照");
        var latest = status.get("latest");
        assertFalse(latest == null, "状态里应能看到最近一次快照");
    }

    @Test
    @DisplayName("回归：全新空工作区的首轮对话新建文件后，必须能查到该文件的变更")
    void 空工作区首轮新建文件可被查到(@TempDir Path temp) throws Exception {
        // 用户实测场景：新开会话（空目录）→ 让模型写一个 BubbleSort.java → 点开版本历史
        // 曾经在这里出问题：前端因为一处嵌套 if，列表恒为空，界面一直显示「这个快照没有文件变更」。
        // 本用例锁住后端的这一环：空目录 → 首轮 → 新建文件，必须能查出来。
        Path workspace = temp.resolve("empty-ws");
        Files.createDirectories(workspace);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        // 轮次开始（此时目录为空，不会产生基线提交）
        service.beginTurn(1L, workspace.toString());
        assertEquals(0, service.status(workspace.toString()).get("commitCount"), "空目录不应产生空提交");

        // 模型写入新文件
        Files.writeString(
                workspace.resolve("BubbleSort.java"),
                "public class BubbleSort {\n    static void sort(int[] a) {}\n}\n",
                StandardCharsets.UTF_8);

        // 轮次结束 → 应有快照
        assertTrue(service.endTurn(1L, "帮我用Java写一个冒泡排序吧", workspace.toString()), "新建文件后应产生快照");

        var commits = service.commits(workspace.toString(), 0);
        assertFalse(commits.isEmpty(), "快照列表不能为空，否则界面会显示「这个快照没有文件变更」");

        String hash = String.valueOf(commits.get(0).get("hash"));
        var detail = service.commitDetail(workspace.toString(), hash);
        assertEquals(1, detail.get("fileCount"), "该快照应记录 1 个变更文件（正是前端列表的数据来源）");
        @SuppressWarnings("unchecked")
        var files = (java.util.List<java.util.Map<String, Object>>) detail.get("files");
        assertEquals("BubbleSort.java", files.get(0).get("path"));
        assertEquals("A", files.get(0).get("status"), "新建文件状态应为 A（新增）");

        // 前端点开文件时用的接口：新增文件的 before 为空、after 是完整内容
        var diff = service.fileDiff(workspace.toString(), hash, "BubbleSort.java");
        assertEquals("", diff.get("before"));
        assertTrue(String.valueOf(diff.get("after")).contains("class BubbleSort"));
        assertEquals("A", diff.get("status"));
    }

    @Test
    @DisplayName("有文件变更时提交快照，并能取到文件的前后全文")
    void 变更后可查看前后全文(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Path file = workspace.resolve("src/App.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class App {}\n", StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        service.beginTurn(7L, workspace.toString());
        Files.writeString(file, "class App { int a; }\n", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("NEW.md"), "新增文件\n", StandardCharsets.UTF_8);
        assertTrue(service.endTurn(7L, "改造 App", workspace.toString()), "有变更时应产生快照");

        var commits = service.commits(workspace.toString(), 0);
        assertFalse(commits.isEmpty());
        // 最新的那条就是本轮快照（基线在下一条）
        String hash = String.valueOf(commits.get(0).get("hash"));
        assertTrue(String.valueOf(commits.get(0).get("subject")).contains("对话快照"), "提交标题应能认出是对话快照");

        var detail = service.commitDetail(workspace.toString(), hash);
        assertEquals(2, detail.get("fileCount"), "本轮应记录两个变更文件");

        var diff = service.fileDiff(workspace.toString(), hash, "src/App.java");
        assertEquals("class App {}\n", diff.get("before"));
        assertEquals("class App { int a; }\n", diff.get("after"));
        assertEquals("M", diff.get("status"));

        var added = service.fileDiff(workspace.toString(), hash, "NEW.md");
        assertEquals("", added.get("before"), "新增文件的 before 应为空");
        assertEquals("新增文件\n", added.get("after"));
        assertEquals("A", added.get("status"));
        assertEquals(true, added.get("beforeEmpty"));
    }

    @Test
    @DisplayName("没有文件变更时不产生空提交")
    void 无变更不提交(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), GIT_FILE_PROBE, StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        service.beginTurn(1L, workspace.toString());
        assertFalse(service.endTurn(1L, "什么也没改", workspace.toString()), "无变更不应提交");
        assertFalse(service.endTurn(1L, "还是没改", workspace.toString()), "重复调用同样不应提交");
    }

    @Test
    @DisplayName("开关关闭 / 工作区非法时安静跳过，绝不抛异常")
    void 关闭或非法工作区时静默跳过(@TempDir Path temp) {
        VersionControlService disabled = service(temp.resolve("vc-off"), false);
        disabled.beginTurn(1L, temp.toString());
        assertFalse(disabled.endTurn(1L, "x", temp.toString()));
        assertEquals(false, disabled.status(temp.toString()).get("enabled"));

        VersionControlService enabled = service(temp.resolve("vc-on"), true);
        // 不存在的目录、空路径、非法路径：一律安静返回，不能抛
        enabled.beginTurn(1L, temp.resolve("not-exist").toString());
        assertFalse(enabled.endTurn(1L, "x", temp.resolve("not-exist").toString()));
        assertFalse(enabled.endTurn(1L, "x", ""));
        assertFalse(enabled.endTurn(1L, "x", null));
        assertEquals(false, enabled.status(temp.resolve("not-exist").toString()).get("installed"));
    }

    @Test
    @DisplayName("非法的快照标识与越界文件路径会被拒绝")
    void 非法入参被拒绝(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), GIT_FILE_PROBE, StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }
        service.beginTurn(1L, workspace.toString());
        String hash =
                String.valueOf(service.commits(workspace.toString(), 1).get(0).get("hash"));

        // 哈希会被拼进 git 参数，必须以十六进制校验挡住
        assertThrowsBiz(() -> service.commitDetail(workspace.toString(), "--output=/tmp/x"));
        // 相对路径里不允许出现 ..
        assertThrowsBiz(() -> service.fileDiff(workspace.toString(), hash, "../../etc/passwd"));
        assertThrowsBiz(() -> service.fileDiff(workspace.toString(), hash, "/etc/passwd"));
    }

    private void assertThrowsBiz(Runnable runnable) {
        try {
            runnable.run();
        } catch (com.deepseek.harness.common.BizException e) {
            return;
        }
        throw new AssertionError("期望抛出 BizException，但没有");
    }
}
