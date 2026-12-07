package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 「Agent 主目录放在来源会话工作区下」这条新布局。
 *
 * <h2>为什么要放在会话工作区下</h2>
 *
 * <p>用户的真实路径是「在一个项目会话里做出东西 → 转成 Agent」。
 * 把 Agent 主目录放在<b>那个会话的工作区</b>下的 {@code agent_workspaces/agent-{id}}，
 * 「会话产物 → Agent 知识库」就在同一棵树里，复制是本地的、语义直观：
 * 用户在自己的项目目录里就能看到 Agent 的文件夹。
 *
 * <h2>为什么路径必须落库</h2>
 *
 * <p>主目录位置一旦依赖「源会话的工作区」，就跟着源会话一起漂移：
 * 源会话被彻底删除后就再也查不到它指向哪个目录。因此转出时把最终路径
 * 写进 {@code agent.workspace_dir}，之后一律以它为准——
 * 否则会出现「Agent 还在，但知识库凭空找不到了」。
 *
 * <p>下面三组用例分别锁住：布局、落库优先、以及「应用自己的目录不该被当成过宽来源」。
 */
class AgentDirUnderSessionTest {

    @TempDir
    Path tempRoot;

    private AgentWorkspaceService service;

    @BeforeEach
    void setUp() {
        HarnessProperties props = new HarnessProperties();
        // 数据目录也指到临时目录，保证与真实环境完全隔离
        props.setDataDir(tempRoot.resolve("data").toString());
        service = new AgentWorkspaceService(props);
    }

    // ------------------------------------------------------------------
    // 1. 布局：会话工作区下
    // ------------------------------------------------------------------

    @Test
    void Agent主目录建在会话工作区下的agent_workspaces里() throws IOException {
        Path ws = tempRoot.resolve("my-project");
        Files.createDirectories(ws);

        Path dir = service.agentDirUnderSession(ws.toString(), 7L);

        assertEquals(ws.resolve("agent_workspaces").resolve("agent-7"), dir);
        // 关键：不在全局数据目录下，而是在用户工作区里
        assertTrue(dir.startsWith(ws), "应位于会话工作区之下");
    }

    @Test
    void 会话工作区为空时退回全局约定() {
        Path dir = service.agentDirUnderSession(null, 7L);

        // 退回 {dataDir}/agent_workspaces/agent-7，而不是抛异常
        assertTrue(dir.endsWith(Path.of("agent_workspaces", "agent-7")));
        assertTrue(dir.startsWith(tempRoot.resolve("data")), "应落在全局数据目录下");
    }

    @Test
    void 会话工作区路径非法时也退回全局约定不抛异常() {
        Path dir = service.agentDirUnderSession("   ", 7L);

        assertTrue(dir.endsWith(Path.of("agent-7")));
    }

    // ------------------------------------------------------------------
    // 2. 落库路径优先（这是「源会话被删后仍能找到知识库」的保证）
    // ------------------------------------------------------------------

    @Test
    void 有落库路径时以它为准() {
        Path stored = tempRoot.resolve("some-ws").resolve("agent_workspaces").resolve("agent-7");

        Path dir = service.resolveAgentDir(7L, stored.toString());

        assertEquals(stored, dir);
    }

    @Test
    void 没有落库路径时退回全局约定() {
        Path dir = service.resolveAgentDir(7L, null);

        assertTrue(dir.endsWith(Path.of("agent_workspaces", "agent-7")));
    }

    @Test
    void 落库路径无法解析时退回全局约定而不炸() {
        // 说明：不同平台对「什么算非法路径」判定不同，\u0000 在部分 JDK 上并不会抛异常，
        // 因此这里挑一个确定会被拒绝的形态。重点不是这条字符串，
        // 而是「解析失败必须退回全局约定，而不是把异常抛给调用方」。
        Path dir = service.resolveAgentDir(7L, "?:\\<>|*bad?path");

        assertTrue(dir.endsWith(Path.of("agent-7")), "解析失败应退回全局约定，实际：" + dir);
    }

    // ------------------------------------------------------------------
    // 3. 知识库读写都走给定目录
    // ------------------------------------------------------------------

    @Test
    void 在会话工作区建的Agent其知识库可被读写() throws IOException {
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path dir = service.agentDirUnderSession(ws.toString(), 7L);

        service.ensureAgentDir(dir, 7L, "会议助手");
        assertTrue(Files.exists(dir.resolve("README.md")), "应生成 README");

        Files.writeString(dir.resolve("规范.md"), "必须包含结论", StandardCharsets.UTF_8);
        String desc = service.describeAgentDir(dir, 7L);
        assertTrue(desc.contains("规范.md"));
        assertTrue(desc.contains("必须包含结论"));
    }

    @Test
    void 删除Agent主目录只认agent数字形态的目录名() throws IOException {
        // 形态正确：允许删
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path dir = service.agentDirUnderSession(ws.toString(), 7L);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("x.md"), "x", StandardCharsets.UTF_8);

        service.deleteAgentDir(dir);

        assertFalse(Files.exists(dir), "agent-7 形态的目录应可被删除");
    }

    @Test
    void 非agent形态的路径拒绝删除() throws IOException {
        // 形态不对：拒绝（防止误删用户自己的项目目录）
        Path dangerous = tempRoot.resolve("my-project");
        Files.createDirectories(dangerous);
        Files.writeString(dangerous.resolve("important.txt"), "别删我", StandardCharsets.UTF_8);

        service.deleteAgentDir(dangerous);

        assertTrue(Files.exists(dangerous.resolve("important.txt")), "非 agent-N 形态的目录绝不能被删");
    }

    // ------------------------------------------------------------------
    // 4. 复制：应用自己的目录不能被当成「过宽来源」
    // ------------------------------------------------------------------

    @Test
    void 从应用自己的临时目录复制不被拒绝() throws IOException {
        // 这正是之前一直刷 WARN 的场景：临时会话目录位于 {dataDir}/temp_dir/... 下
        Path tempSession = tempRoot.resolve("data").resolve("temp_dir").resolve("abc");
        Files.createDirectories(tempSession);
        Files.writeString(tempSession.resolve("产出.md"), "会话产出的内容", StandardCharsets.UTF_8);

        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);

        int copied = service.copySessionFilesToAgentDir(agentDir, 7L, tempSession.toString());

        assertTrue(copied > 0, "应用自己的 temp_dir 应当允许复制，实际复制数：" + copied);
        assertTrue(Files.exists(agentDir.resolve("产出.md")), "文件应真的被复制过去");
    }

    @Test
    void 家目录本身仍然被拒绝() {
        String home = System.getProperty("user.home");
        Path ws = tempRoot.resolve("proj");

        int copied = service.copySessionFilesToAgentDir(service.agentDirUnderSession(ws.toString(), 7L), 7L, home);

        assertEquals(0, copied, "整个家目录（含 .ssh 等凭据）不该被复制");
    }

    @Test
    void 用户普通项目目录可以复制() throws IOException {
        Path proj = tempRoot.resolve("user-project");
        Files.createDirectories(proj);
        Files.writeString(proj.resolve("需求.md"), "需求内容", StandardCharsets.UTF_8);
        Path agentDir = service.agentDirUnderSession(proj.toString(), 7L);

        int copied = service.copySessionFilesToAgentDir(agentDir, 7L, proj.toString());

        assertTrue(copied > 0, "用户自己的项目目录应当允许复制（这正是功能的意义）");
    }
}
