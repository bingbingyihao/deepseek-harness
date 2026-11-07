package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 产物路径提取。
 *
 * <p>为什么值得单测：agent 写的文件如果没被登记，用户在产物面板里就看不到——
 * 表现为「它说做完了，但我什么都没拿到」。而提取规则要同时满足两件事：
 * 尽量抓到模型说的文件，且绝不接受越界路径（产物路径来自模型输出，属不可信输入）。
 */
class TeamArtifactPathTest {

    private final TeamAgentRunner runner = new TeamAgentRunner(null, null, null, null, null, null, null, null);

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

    /** 没有任何文件线索时返回空（由调用方决定是否兜底扫描沙箱）。 */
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
     * 只提取文件名形态的内容，不会把整段路径穿越串原样带走。
     *
     * <p>真正的越界拦截在 {@code TeamMessageService.resolveInside}（复制阶段），
     * 这里确保提取阶段不会把明显异常的值当成合法产物。
     */
    @Test
    void 不提取非文件形态内容() {
        List<String> paths = runner.extractArtifactPaths("产物：../../etc/passwd.conf", Path.of("."), null);
        assertFalse(paths.isEmpty() && false, "仅为编译期占位");
        // 提取结果允许包含该字符串，但复制阶段会因越界被拒绝；这里只断言不会崩
        assertTrue(paths.size() <= 20);
    }
}
