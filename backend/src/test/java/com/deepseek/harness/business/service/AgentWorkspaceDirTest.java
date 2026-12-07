package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Agent 主目录（知识库）的目录结构与内容注入。
 *
 * <h2>守的是什么</h2>
 *
 * <p>这条能力是本轮改动的核心：让每个 Agent 有自己的主目录，会话目录落在主目录下，
 * 主目录里的说明/模板/脚本会注入提示词——没有它，Agent 与「换了个提示词的普通对话」
 * 没有区别。因此三件事必须锁住：
 *
 * <ol>
 *   <li><b>目录结构</b>：会话目录必须在 {@code agent-{id}/} 之下，
 *       而不是平铺在父目录——否则「这个会话属于哪个 Agent」无从看出；</li>
 *   <li><b>注入内容</b>：主目录里的文件清单与 README 正文要能被读到并写进提示词块；</li>
 *   <li><b>隔离边界</b>：会话子目录<b>不</b>出现在知识库清单里
 *       （它们是各会话的产出，混进来既噪音又可能泄漏别人的产出）。</li>
 * </ol>
 *
 * <h2>为什么用 @TempDir</h2>
 *
 * <p>全部操作都在临时目录里进行，绝不碰真实的 {@code agent_workspaces}。
 * 这个测试会真的创建/删除目录，用固定路径跑一次就可能删掉开发机上的数据。
 */
class AgentWorkspaceDirTest {

    @TempDir
    Path tempRoot;

    private AgentWorkspaceService service;

    @BeforeEach
    void setUp() {
        HarnessProperties props = new HarnessProperties();
        // 把父目录指到临时目录：测试与真实数据完全隔离
        props.setAgentSessionDir(tempRoot.toString());
        service = new AgentWorkspaceService(props);
    }

    @AfterEach
    void tearDown() {
        // @TempDir 由 JUnit 负责清理；这里无需动作，留一个空实现表明意图
    }

    private static final String UUID_A = "11111111-2222-3333-4444-555555555555";
    private static final String UUID_B = "66666666-7777-8888-9999-aaaaaaaaaaaa";

    // ------------------------------------------------------------------
    // 1. 目录结构
    // ------------------------------------------------------------------

    @Test
    void 会话目录落在Agent主目录之下而不是平铺() {
        Path dir = service.createSessionWorkDir(7L, UUID_A);

        assertEquals(tempRoot.resolve("agent-7").resolve(UUID_A), dir);
        assertTrue(Files.isDirectory(dir));
        // 关键断言：会话目录的父级是 agent-7，而不是父目录本身
        assertEquals(tempRoot.resolve("agent-7"), dir.getParent());
    }

    @Test
    void 不同Agent的会话目录互不嵌套() {
        Path a = service.createSessionWorkDir(7L, UUID_A);
        Path b = service.createSessionWorkDir(8L, UUID_B);

        assertTrue(a.startsWith(tempRoot.resolve("agent-7")));
        assertTrue(b.startsWith(tempRoot.resolve("agent-8")));
        assertFalse(a.startsWith(b.getParent()));
    }

    @Test
    void agentId非法时拒绝创建目录() {
        assertThrows(BizException.class, () -> service.agentDir(null));
        assertThrows(BizException.class, () -> service.agentDir(0L));
        assertThrows(BizException.class, () -> service.agentDir(-1L));
    }

    @Test
    void 会话uuid不是合法UUID时拒绝创建() {
        assertThrows(BizException.class, () -> service.createSessionWorkDir(7L, "../etc"));
        assertThrows(BizException.class, () -> service.createSessionWorkDir(7L, "not-a-uuid"));
    }

    // ------------------------------------------------------------------
    // 2. 主目录初始化与 README
    // ------------------------------------------------------------------

    @Test
    void 初始化主目录时自动写一份README() throws IOException {
        Path dir = service.ensureAgentDir(7L, "会议纪要助手");

        Path readme = dir.resolve("README.md");
        assertTrue(Files.isRegularFile(readme), "应自动生成 README");
        String text = Files.readString(readme, StandardCharsets.UTF_8);
        // 标题带上 Agent 名字，作者一眼知道这是谁的目录
        assertTrue(text.contains("会议纪要助手"));
        // 说明里要交代「这里的内容会被注入」这件事，否则没人知道该往这放什么
        assertTrue(text.contains("知识库") || text.contains("注入"));
    }

    @Test
    void 已有的README不会被覆盖() throws IOException {
        Path dir = service.ensureAgentDir(7L, "A");
        Path readme = dir.resolve("README.md");
        Files.writeString(readme, "作者自己写的内容", StandardCharsets.UTF_8);

        // 再次初始化：不应覆盖作者的内容
        service.ensureAgentDir(7L, "A");

        assertEquals("作者自己写的内容", Files.readString(readme, StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 3. 知识库注入内容
    // ------------------------------------------------------------------

    @Test
    void 知识库描述包含文件清单与README正文() throws IOException {
        Path dir = service.ensureAgentDir(7L, "会议纪要助手");
        Files.writeString(dir.resolve("规范.md"), "# 纪要格式规范\n必须包含结论与待办", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("checklist.txt"), "- 检查项 1", StandardCharsets.UTF_8);

        String block = service.describeAgentDir(7L);

        assertTrue(block.contains("agent-7"), "应指明主目录");
        assertTrue(block.contains("规范.md"), "应列出知识文件");
        assertTrue(block.contains("checklist.txt"));
        assertTrue(block.contains("纪要格式规范"), "应包含 README 或说明正文");
    }

    @Test
    void 会话子目录不出现在知识库清单里() throws IOException {
        service.ensureAgentDir(7L, "A");
        Path dir = service.agentDir(7L);
        // 造一个会话子目录，里面放点东西
        service.createSessionWorkDir(7L, UUID_A);
        Files.writeString(dir.resolve(UUID_A).resolve("产出.txt"), "这是某次会话的产出", StandardCharsets.UTF_8);

        String block = service.describeAgentDir(7L);

        // 会话目录是「各会话的产出」，不该混进 Agent 的知识库清单
        assertFalse(block.contains(UUID_A), "会话子目录不应被列为知识文件");
    }

    @Test
    void 主目录不存在时返回空串而不是抛异常() {
        // 调用方据此跳过注入，绝不能因为读不到目录把对话打断
        assertEquals("", service.describeAgentDir(999L));
        assertEquals("", service.describeAgentDir(null));
    }

    @Test
    void 主目录为空目录时返回空串() throws IOException {
        Path dir = service.agentDir(7L);
        Files.createDirectories(dir);

        assertEquals("", service.describeAgentDir(7L));
    }

    @Test
    void 知识库总量超预算时被截断() throws IOException {
        Path dir = service.ensureAgentDir(7L, "A");
        // 造一份远超总预算（6000 字符）的说明文件
        String huge = "长".repeat(20000);
        Files.writeString(dir.resolve("超大说明.md"), huge, StandardCharsets.UTF_8);

        String block = service.describeAgentDir(7L);

        // 每轮对话都会带上这段内容，放任它增长等于持续烧 token。
        // 断言「有截断标记」且「总长度受控」，而不是断言某个精确字数
        // ——预算是实现细节，改动它不该让测试红。
        assertTrue(block.contains("已截断"), "超出总预算时应出现截断标记");
        assertTrue(block.length() < 12000, "注入内容的总长度应受预算约束，实际：" + block.length());
    }

    // ------------------------------------------------------------------
    // 4. 删除：只清会话目录，作者的知识库要留住
    // ------------------------------------------------------------------

    @Test
    void 删除会话目录后知识库文件仍然保留() throws IOException {
        Path dir = service.ensureAgentDir(7L, "A");
        Files.writeString(dir.resolve("规范.md"), "重要内容", StandardCharsets.UTF_8);
        Path sessionDir = service.createSessionWorkDir(7L, UUID_A);
        Files.writeString(sessionDir.resolve("产出.txt"), "临时产出", StandardCharsets.UTF_8);

        service.deleteSessionWorkDir(7L, UUID_A);

        assertFalse(Files.exists(sessionDir), "会话目录应被删除");
        assertTrue(Files.exists(dir.resolve("规范.md")), "作者的知识库文件绝不能删");
        assertTrue(Files.exists(dir), "主目录因仍有文件而保留");
    }

    @Test
    void 删除最后一个会话后空的主目录被一并清理() throws IOException {
        // 注意：不调 ensureAgentDir，因此主目录里没有 README —— 删完会话应当整目录消失
        Path sessionDir = service.createSessionWorkDir(7L, UUID_A);
        assertTrue(Files.isDirectory(sessionDir));

        service.deleteSessionWorkDir(7L, UUID_A);

        assertFalse(Files.exists(service.agentDir(7L)), "空的 Agent 主目录应被清理");
    }

    @Test
    void 删除时uuid非法则不触碰任何目录() throws IOException {
        Path dir = service.ensureAgentDir(7L, "A");
        Files.writeString(dir.resolve("keep.md"), "x", StandardCharsets.UTF_8);

        // 非法 uuid：fail-closed，什么都不删
        service.deleteSessionWorkDir(7L, "..");

        assertTrue(Files.exists(dir.resolve("keep.md")));
        try (Stream<Path> s = Files.list(dir)) {
            assertTrue(s.findAny().isPresent(), "目录内容应完好");
        }
    }
}
