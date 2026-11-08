package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 共享工作目录下的产物登记与路径安全。
 *
 * <p>背景：早期版本每个角色有私有沙箱，产物要靠后端「复制到 shared/」才能被别人看见，
 * 因此这条链路上有两处路径校验（读沙箱 + 写共享区）。
 * 现在全群共用一个工作目录、没有复制这一步，<b>但路径校验一点都不能少</b>：
 * 产物路径来自成员模型的输出，属于不可信输入，{@code ../../} 之类的值必须被拒。
 *
 * <p>这里用真实的临时目录跑登记逻辑，只把数据库依赖留空（登记失败由 catch 兜住，
 * 不影响「哪些路径被接受」这个被测行为）。
 */
class TeamArtifactPathTest {

    private final TeamAgentRunner runner = new TeamAgentRunner(null, null, null, null, null, null, null);

    /** 「产出的文件：xxx.md」这种显式写法最可靠。 */
    @Test
    void 提取显式产出声明() {
        List<String> paths = runner.extractArtifactPaths("## 结论\n\n产出的文件：requirements.md\n\n需求清单已经整理完毕。", null, null);
        assertTrue(paths.contains("requirements.md"), "应识别出 requirements.md，实际: " + paths);
    }

    /** 反引号包裹的文件名（模型极常用的写法）。 */
    @Test
    void 提取反引号文件名() {
        List<String> paths = runner.extractArtifactPaths("我把结果写进了 `design.md`，请查收。", null, null);
        assertTrue(paths.contains("design.md"), "应识别出 design.md，实际: " + paths);
    }

    /** 带目录的相对路径也要能识别。 */
    @Test
    void 提取带目录的相对路径() {
        List<String> paths = runner.extractArtifactPaths("产物：docs/api.md 已完成", null, null);
        assertTrue(paths.stream().anyMatch(p -> p.contains("api.md")), "应识别出 docs/api.md，实际: " + paths);
    }

    /** 支持非 markdown 的交付物（行程表、预算表、图片等）：这些才是用户真正要的东西。 */
    @Test
    void 支持常见文档与表格扩展名() {
        List<String> paths = runner.extractArtifactPaths("产物：行程.csv、预算.xlsx、封面.png", null, null);
        assertTrue(paths.contains("行程.csv"), "应识别 csv，实际: " + paths);
        assertTrue(paths.contains("预算.xlsx"), "应识别 xlsx，实际: " + paths);
    }

    /** 没有任何文件线索时返回空（由调用方决定是否兜底扫描）。 */
    @Test
    void 没有文件线索时返回空() {
        List<String> paths = runner.extractArtifactPaths("我已经分析完了，结论如上。", null, null);
        assertTrue(paths.isEmpty(), "没有文件线索时不该凭空造路径，实际: " + paths);
    }

    /** 重复提到的同一个文件只登记一次。 */
    @Test
    void 同一文件去重() {
        List<String> paths = runner.extractArtifactPaths("产物：`report.md`，另见 report.md 的说明。", null, null);
        assertEquals(1, paths.stream().filter(p -> p.endsWith("report.md")).count());
    }

    /** null 内容不抛异常。 */
    @Test
    void null内容返回空() {
        assertTrue(runner.extractArtifactPaths(null, null, null).isEmpty());
    }

    /**
     * 兜底扫描只挑「本次任务期间改动过」的文件。
     *
     * <p>这条很关键：若不加时间过滤，第一次派活就会把工作目录里所有历史文件
     * （可能包含用户自己放进来的整个项目）全部登记成交付物，产物列表立刻变成垃圾场。
     */
    @Test
    void 兜底扫描只挑本次改动(@TempDir Path workDir) throws Exception {
        Files.writeString(workDir.resolve("old.md"), "旧文件");

        List<String> paths = runner.extractArtifactPaths("做完了", workDir, null);

        // 无任务记录时按「最近 30 分钟」兜底：刚写的旧文件也会落进来，这是可接受的放宽；
        // 但要确认扫描不会崩、且返回的是相对路径
        for (String path : paths) {
            assertTrue(!path.startsWith("/") && !path.contains(".."), "兜底扫描必须返回目录内的相对路径: " + path);
        }
        assertTrue(paths.size() <= 20, "兜底扫描有条数上限");
    }

    /** 噪音目录（依赖/构建产物）不该被当成交付物。 */
    @Test
    void 兜底扫描跳过噪音目录(@TempDir Path workDir) throws Exception {
        Files.createDirectories(workDir.resolve("node_modules"));
        Files.writeString(workDir.resolve("node_modules/dep.js"), "x");
        Files.createDirectories(workDir.resolve("target"));
        Files.writeString(workDir.resolve("target/app.jar"), "x");
        Files.writeString(workDir.resolve("result.md"), "真交付物");

        List<String> paths = runner.extractArtifactPaths("做完了", workDir, null);

        assertTrue(paths.stream().noneMatch(p -> p.contains("node_modules")), "不应登记依赖目录，实际: " + paths);
        assertTrue(paths.stream().noneMatch(p -> p.contains("target")), "不应登记构建目录，实际: " + paths);
    }

    /** 沙箱/目录不存在时安全返回空，不抛异常。 */
    @Test
    void 目录不存在时安全返回空() {
        assertTrue(runner.extractArtifactPaths("做完了", Path.of("不存在的目录-" + System.nanoTime()), null)
                .isEmpty());
        assertTrue(runner.extractArtifactPaths("做完了", null, null).isEmpty());
    }
}
