package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 只读角色的交付文档代写。
 *
 * <p>背景（真实踩过）：需求收集师、设计文档输出师这类角色只有只读权限，
 * 它们的产出一开始只存在于回复正文里，产物面板空空如也——用户拿不到需求清单和设计文档，
 * 而这恰恰是整个流程里最该沉淀下来的东西。
 *
 * <p>修法不是给它们加写权限（那会连带 run_command 等执行能力），而是由后端把正文代写成文件。
 * 这几条断言就是在守住这个行为。
 */
class TeamAgentRunnerDocFallbackTest {

    private final TeamAgentRunner runner = new TeamAgentRunner(null, null, null, null, null, null, null, null);

    /** 只读角色（这里用需求分析师）没产出文件时，后端代写一份默认名文档。 */
    @Test
    void 只读角色正文被落成交付文档(@TempDir Path sandbox) throws Exception {
        List<String> content = List.of("## 需求规格说明", "", "- 功能点：登录", "- 功能点：任务 CRUD");
        String body = String.join("\n", content);

        Path produced =
                runner.materializeDocIfMissing(TeamRoles.require(TeamRoles.REQUIREMENT_ANALYST), body, sandbox, null);

        assertNotNull(produced, "只读角色应能拿到一份代写的交付文档");
        assertTrue(Files.exists(produced));
        assertEquals("requirement-spec.md", produced.getFileName().toString());
        assertEquals(body, Files.readString(produced), "代写内容应与角色结论完全一致");
    }

    /**
     * 各角色文档名必须固定：同一环节反复迭代时覆盖同一份，而不是堆一堆 v1/v2。
     *
     * <p>每个角色用各自的沙箱子目录：生产环境里每个角色都有独立沙箱（见 TeamWorkspaceService），
     * 共用同一个目录不是真实形态，会让「已产出其他文件就不代写」这条规则误伤。
     */
    @Test
    void 各角色文档名固定(@TempDir Path root) {
        assertEquals(
                "requirements.md",
                runner.materializeDocIfMissing(
                                TeamRoles.require(TeamRoles.REQUIREMENT_COLLECTOR), "内容", root.resolve("a"), null)
                        .getFileName()
                        .toString());
        assertEquals(
                "design.md",
                runner.materializeDocIfMissing(
                                TeamRoles.require(TeamRoles.DESIGN_WRITER), "内容", root.resolve("b"), null)
                        .getFileName()
                        .toString());
        assertEquals(
                "acceptance-report.md",
                runner.materializeDocIfMissing(TeamRoles.require(TeamRoles.ACCEPTOR), "内容", root.resolve("c"), null)
                        .getFileName()
                        .toString());
    }

    /** 多轮迭代覆盖同一份文件，不产生 v1/v2/v3 垃圾。 */
    @Test
    void 多轮迭代覆盖同名文件(@TempDir Path sandbox) throws Exception {
        TeamRoles.Role role = TeamRoles.require(TeamRoles.DESIGN_WRITER);
        Path first = runner.materializeDocIfMissing(role, "第一版设计", sandbox, null);
        Path second = runner.materializeDocIfMissing(role, "第二版设计", sandbox, null);

        assertEquals(first, second, "同一角色的交付文档应始终是同一个文件");
        assertEquals("第二版设计", Files.readString(second));
        try (var files = Files.list(sandbox)) {
            assertEquals(1, files.count(), "沙箱里只该有一份设计文档，不应堆积历史版本");
        }
    }

    /** 正文为空时不生成空文件（避免产物面板出现一堆空文档）。 */
    @Test
    void 空正文不代写(@TempDir Path sandbox) {
        TeamRoles.Role role = TeamRoles.require(TeamRoles.REQUIREMENT_COLLECTOR);
        assertNull(runner.materializeDocIfMissing(role, "", sandbox, null));
        assertNull(runner.materializeDocIfMissing(role, null, sandbox, null));
        assertNull(runner.materializeDocIfMissing(role, "   ", sandbox, null));
    }

    /** 沙箱缺失时安全返回 null，不抛异常（导出/清理竞态下也不能让整轮任务失败）。 */
    @Test
    void 沙箱缺失时安全返回空() {
        assertNull(
                runner.materializeDocIfMissing(TeamRoles.require(TeamRoles.REQUIREMENT_COLLECTOR), "内容", null, null));
    }
}
