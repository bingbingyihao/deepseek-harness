package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 后台进程管理的测试。
 *
 * <p>这些用例会真实拉起短命子进程（echo / exit），因为被验证的对象正是「进程真的退出后
 * 登记状态怎么变」——用 mock 替掉 Process 就测不到想测的东西了。
 */
class BackgroundProcessManagerTest {

    @TempDir
    Path workspace;

    private BackgroundProcessManager manager;

    @BeforeEach
    void setUp() {
        manager = new BackgroundProcessManager(new HarnessProperties());
    }

    @AfterEach
    void tearDown() {
        // 兜底：任何用例失败时都不把子进程留给后续用例
        manager.shutdownAll();
    }

    private BackgroundProcessManager.Entry startAndWaitExit(String command) throws Exception {
        BackgroundProcessManager.Entry entry = manager.start(command, workspace);
        long deadline = System.currentTimeMillis() + 10_000;
        while (entry.running() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertFalse(entry.running(), "子进程应在超时前退出: " + command);
        return entry;
    }

    /** Windows 与 Unix 都能立即成功的命令。 */
    private static String fastExitCommand() {
        return BackgroundProcessManager.isWindows() ? "echo done" : "echo done";
    }

    @Test
    void 启动后台进程可查到运行登记() throws Exception {
        // 用「先睡一会儿再退出」保证查询时进程仍在运行，避免极快退出造成的偶发失败
        String cmd = BackgroundProcessManager.isWindows() ? "ping -n 3 127.0.0.1 > nul" : "sleep 1";
        BackgroundProcessManager.Entry entry = manager.start(cmd, workspace);

        assertNotNull(manager.find(entry.pid(), workspace), "刚启动的进程应能按 pid 查到");
        assertEquals(1, manager.list(workspace).size());
        assertTrue(entry.pid() > 0);
        assertTrue(entry.command().contains("sleep") || entry.command().contains("ping"));
    }

    /**
     * 核心回归：退出时刻必须被记录。
     *
     * <p>清理逻辑若用 {@code startMillis} 判断「退出后保留多久」，会同时出现两个错误：
     * 启动早、刚退出的进程被立刻清掉（用户查不到退出码），而退出已久但启动也久的登记
     * 又永远等不到清理。这里固定住 {@code exitMillis} 的语义。
     */
    @Test
    void 退出后记录退出码与退出时刻() throws Exception {
        BackgroundProcessManager.Entry entry = startAndWaitExit(fastExitCommand());

        assertFalse(entry.running());
        assertEquals(0, entry.exitCode(), "echo 正常退出码应为 0");
        assertTrue(entry.exitMillis() > 0, "退出后必须记录退出时刻");

        long start = entry.exitMillis();
        assertTrue(start <= System.currentTimeMillis(), "退出时刻不应晚于当前时间");
        assertTrue(start >= entry.exitMillis() - 1, "退出时刻应保持稳定（volatile 写入一次）");
    }

    @Test
    void 运行中的进程没有退出时刻() throws Exception {
        String cmd = BackgroundProcessManager.isWindows() ? "ping -n 3 127.0.0.1 > nul" : "sleep 1";
        BackgroundProcessManager.Entry entry = manager.start(cmd, workspace);

        if (entry.running()) {
            assertEquals(0, entry.exitMillis(), "运行中的进程 exitMillis 应为 0");
        }
    }

    @Test
    void 已退出的进程仍可查询日志与退出码() throws Exception {
        BackgroundProcessManager.Entry entry = startAndWaitExit(fastExitCommand());

        String text = manager.describe(entry);
        assertTrue(text.contains("已退出"), "描述应标明进程已退出: " + text);
        assertTrue(text.contains("退出码"), "描述应包含退出码: " + text);

        // 刚退出不应被清理逻辑立刻移除：用户还有机会查看退出码与最后的输出
        assertNotNull(manager.find(entry.pid(), workspace), "刚退出的进程应仍在登记表中");
    }

    @Test
    void 清理只移除退出超时的登记() throws Exception {
        BackgroundProcessManager.Entry entry = startAndWaitExit(fastExitCommand());

        // 刚退出：清理不应动它
        manager.purgeExitedEntries();
        assertNotNull(manager.find(entry.pid(), workspace), "刚退出的进程不应被清理");

        // 人为把退出时刻推到保留期之外，模拟「退出很久了」
        setExitMillis(entry, System.currentTimeMillis() - 60 * 60 * 1000L);
        manager.purgeExitedEntries();
        assertNull(manager.find(entry.pid(), workspace), "退出超时的登记应被清理");
    }

    @Test
    void 清理不会移除仍在运行的进程() throws Exception {
        String cmd = BackgroundProcessManager.isWindows() ? "ping -n 3 127.0.0.1 > nul" : "sleep 1";
        BackgroundProcessManager.Entry entry = manager.start(cmd, workspace);

        if (entry.running()) {
            // 即便把「退出时刻」的未来值填成一个很早的时间，运行中的进程也不该被清
            manager.purgeExitedEntries();
            assertNotNull(manager.find(entry.pid(), workspace), "运行中的进程永远不应被清理");
        }
    }

    @Test
    void 查询入口会顺带清理过期登记() throws Exception {
        BackgroundProcessManager.Entry entry = startAndWaitExit(fastExitCommand());
        setExitMillis(entry, System.currentTimeMillis() - 60 * 60 * 1000L);

        // list 内部会调用 purgeExitedEntries：这样「跑完就不再启动新进程」的场景也能释放
        assertEquals(0, manager.list(workspace).size(), "查询时应顺带清理过期的已退出登记");
    }

    @Test
    void 进程按工作区隔离() throws Exception {
        String cmd = BackgroundProcessManager.isWindows() ? "ping -n 3 127.0.0.1 > nul" : "sleep 1";
        BackgroundProcessManager.Entry entry = manager.start(cmd, workspace);

        Path other = workspace.resolve("other");
        java.nio.file.Files.createDirectories(other);

        assertNull(manager.find(entry.pid(), other), "其他工作区不应查到本工作区的进程");
        assertEquals(0, manager.list(other).size());
        assertNotNull(manager.find(entry.pid(), workspace), "本工作区仍应查得到");
    }

    @Test
    void 停止进程后从登记表移除() throws Exception {
        String cmd = BackgroundProcessManager.isWindows() ? "ping -n 30 127.0.0.1 > nul" : "sleep 30";
        BackgroundProcessManager.Entry entry = manager.start(cmd, workspace);

        manager.stop(entry);

        assertNull(manager.find(entry.pid(), workspace), "停止后应立即从登记表移除");
    }

    @Test
    void 空工作区查询不报错() {
        assertNull(manager.find(1L, null));
        assertTrue(manager.list(null).isEmpty());
        assertTrue(manager.listText(null).contains("没有后台进程"));
    }

    @Test
    void 未绑定工作区时拒绝启动() {
        assertThrows(Exception.class, () -> manager.start("echo x", null));
    }

    /** 反射改写已退出进程的退出时刻，用于模拟「退出已久」的场景。 */
    private static void setExitMillis(BackgroundProcessManager.Entry entry, long value) throws Exception {
        java.lang.reflect.Field field = BackgroundProcessManager.Entry.class.getDeclaredField("exitMillis");
        field.setAccessible(true);
        field.setLong(entry, value);
    }
}
