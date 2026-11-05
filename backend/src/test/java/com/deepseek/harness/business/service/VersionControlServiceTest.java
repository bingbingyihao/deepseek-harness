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
        // 对比基线同样会被拼进 git 参数：非法值必须挡住，只放行十六进制与 worktree
        assertThrowsBiz(() -> service.commitDetail(workspace.toString(), hash, "--output=/tmp/x"));
        assertThrowsBiz(() -> service.fileDiff(workspace.toString(), hash, "a.txt", "--exec=rm -rf /"));
    }

    @Test
    @DisplayName("快照会记录本轮的文件数与会话/消息归属，便于聊天区域展示「本轮改了什么」")
    void 快照记录文件数与归属(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("a.txt"), GIT_FILE_PROBE, StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        service.beginTurn(1L, workspace.toString());
        Files.writeString(workspace.resolve("a.txt"), "changed", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("b.txt"), "new", StandardCharsets.UTF_8);
        assertTrue(service.endTurn(1L, 9527L, "改两个文件", workspace.toString()));

        var commits = service.commits(workspace.toString(), 0);
        var latest = commits.get(0);
        assertEquals(2, latest.get("fileCount"), "快照应记录本轮变更文件数");
        assertEquals("1", String.valueOf(latest.get("sessionId")), "快照应记录所属会话");
        assertEquals(9527L, latest.get("messageId"), "快照应记录对应的助手消息 id");

        // 按会话筛选：只回该会话自己的快照，且排除基线
        var mine = service.commitsBySession(workspace.toString(), 1L, 0);
        assertEquals(1, mine.size(), "基线快照不应被当作某一轮的产出");
        assertFalse(Boolean.TRUE.equals(mine.get(0).get("baseline")));
        assertTrue(service.commitsBySession(workspace.toString(), 999L, 0).isEmpty(), "其它会话不应查到本会话的快照");
        assertTrue(service.commitsBySession(workspace.toString(), null, 0).isEmpty(), "会话 id 为空时应安静返回空列表");
    }

    @Test
    @DisplayName("可以指定任意历史版本作为对比基线（含与当前工作区对比）")
    void 支持与指定版本对比(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Path file = workspace.resolve("a.txt");
        Files.writeString(file, "v1", StandardCharsets.UTF_8);
        VersionControlService service = service(temp.resolve("vc"), true);
        if (!gitUsable(service)) {
            return;
        }

        service.beginTurn(1L, workspace.toString());
        Files.writeString(file, "v2", StandardCharsets.UTF_8);
        assertTrue(service.endTurn(1L, 1L, "第一次改", workspace.toString()));

        service.beginTurn(1L, workspace.toString());
        Files.writeString(file, "v3", StandardCharsets.UTF_8);
        assertTrue(service.endTurn(1L, 2L, "第二次改", workspace.toString()));

        var mine = service.commitsBySession(workspace.toString(), 1L, 0);
        String newest = String.valueOf(mine.get(0).get("hash"));
        String older = String.valueOf(mine.get(1).get("hash"));

        // 默认对比父提交：只有 1 个文件、1 行改动
        var byParent = service.commitDetail(workspace.toString(), newest, null);
        assertEquals(1, byParent.get("fileCount"));
        assertEquals(1, byParent.get("additions"), "父提交对比应只统计本轮这一次改动");

        // 与更早的快照对比：等价于「这两轮一共改了什么」
        var byOldest = service.commitDetail(workspace.toString(), newest, older);
        assertEquals(1, byOldest.get("fileCount"));
        assertEquals(
                "v2",
                service.fileDiff(workspace.toString(), newest, "a.txt", older).get("before"));

        // 与当前工作区对比：手工再改一次磁盘上的文件，应能看出来
        Files.writeString(file, "v4", StandardCharsets.UTF_8);
        var againstWorktree = service.commitDetail(workspace.toString(), newest, VersionControlService.WORKTREE);
        assertEquals(1, againstWorktree.get("fileCount"), "与工作区对比应看到手工改动");
        // 断言具体内容而不只是条数：若把 worktree 当 git 参数传给 git，git 会输出报错文本，
        // 那段文本会被当成「一条变更」解析出来——条数依然是 1，但路径与增删行数全错。
        @SuppressWarnings("unchecked")
        var worktreeFiles = (java.util.List<java.util.Map<String, Object>>) againstWorktree.get("files");
        assertEquals("a.txt", worktreeFiles.get(0).get("path"), "与工作区对比应返回真实文件路径");
        assertEquals(1, worktreeFiles.get(0).get("additions"), "v3 → v4 应为一处修改");
        assertEquals(1, worktreeFiles.get(0).get("deletions"));
        var worktreeDiff = service.fileDiff(workspace.toString(), newest, "a.txt", VersionControlService.WORKTREE);
        assertEquals("v3", worktreeDiff.get("before"));
        assertEquals("v4", worktreeDiff.get("after"));

        // 磁盘上已被删除的文件：与工作区对比时应表现为「删除」，after 为空
        Files.delete(file);
        var deleted = service.fileDiff(workspace.toString(), newest, "a.txt", VersionControlService.WORKTREE);
        assertEquals("v3", deleted.get("before"));
        assertEquals("", deleted.get("after"));
        assertEquals(true, deleted.get("afterEmpty"), "磁盘上已不存在的文件应标记 afterEmpty");

        // 越界路径不允许读到工作区之外（与其它 diff 接口同一口径）
        assertThrowsBiz(() ->
                service.fileDiff(workspace.toString(), newest, "../../etc/passwd", VersionControlService.WORKTREE));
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
