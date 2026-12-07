package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Agent 目录结构的「层数」与「知识库可达性」。
 *
 * <h2>上一版的实际问题</h2>
 *
 * <p>两处同时建目录，导致磁盘上出现<b>两个</b> Agent 主目录：
 * <ol>
 *   <li>{@code AgentService#create} 按全局约定建了一个（README 落在那里）；</li>
 *   <li>{@code createFromSession} 又按会话工作区建了一个（会话沙箱落在那里）。</li>
 * </ol>
 *
 * <p>于是用户看到「多包了好几层」，而更严重的是：<b>Agent 读不到知识库里的脚本</b>——
 * 注入时读的是全局那个（只有 README），产物复制进的却是工作区那个。
 *
 * <p>现在把「建目录」收敛到 {@code AgentService#create(userId, dto, parentDir)} 一处，
 * 两条路各自只建一个目录。
 *
 * <h2>目标结构（刻意只有两层 wrapper）</h2>
 *
 * <pre>
 *   {会话工作区}/agent_workspaces/agent-{id}/        ← 知识库（README + 作者的文件）
 *   {会话工作区}/agent_workspaces/agent-{id}/{uuid}/ ← 会话沙箱
 * </pre>
 *
 * <p>不额外套 workspace / data 之类的层级——每多一层，用户在自己的项目目录里
 * 就多一次「点进去」才能看到 Agent 的东西。
 */
class AgentDirLayoutTest {

    @TempDir
    Path tempRoot;

    private AgentWorkspaceService service;

    @BeforeEach
    void setUp() {
        HarnessProperties props = new HarnessProperties();
        props.setDataDir(tempRoot.resolve("data").toString());
        service = new AgentWorkspaceService(props);
    }

    // ------------------------------------------------------------------
    // 1. 层数：只有 agent_workspaces/agent-{id} 两级
    // ------------------------------------------------------------------

    @Test
    void 主目录相对会话工作区只有两层() throws IOException {
        Path ws = tempRoot.resolve("my-project");
        Files.createDirectories(ws);

        Path dir = service.agentDirUnderSession(ws.toString(), 7L);

        // 相对工作区的深度必须是 2：agent_workspaces / agent-7
        Path rel = ws.relativize(dir);
        assertEquals(2, rel.getNameCount(), "应为 agent_workspaces/agent-7 两层，实际：" + rel);
        assertEquals("agent_workspaces", rel.getName(0).toString());
        assertEquals("agent-7", rel.getName(1).toString());
    }

    @Test
    void 会话沙箱在主目录下再一层() throws IOException {
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);

        String uuid = "11111111-2222-3333-4444-555555555555";
        Path sessionDir = service.createSessionWorkDir(agentDir, 7L, uuid);

        // 相对工作区的深度是 3：agent_workspaces / agent-7 / {uuid}
        Path rel = ws.relativize(sessionDir);
        assertEquals(3, rel.getNameCount(), "应为 agent_workspaces/agent-7/{uuid}，实际：" + rel);
        assertTrue(sessionDir.startsWith(agentDir), "会话沙箱应在主目录之下");
    }

    // ------------------------------------------------------------------
    // 2. 知识库内容必须对「同一个主目录」可见（这才是「Agent 拿得到脚本」）
    // ------------------------------------------------------------------

    @Test
    void 放进主目录的脚本会被注入描述读到() throws IOException {
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);
        service.ensureAgentDir(agentDir, 7L, "助手");

        // 用户往知识库里放一个脚本
        Path script = agentDir.resolve("run.sh");
        Files.writeString(script, "#!/bin/sh\necho hello\n", StandardCharsets.UTF_8);

        String desc = service.describeAgentDir(agentDir, 7L);

        assertTrue(desc.contains("run.sh"), "脚本应出现在知识库清单里");
        assertTrue(desc.contains("echo hello"), "脚本正文应被注入（不是只列名字）");
    }

    @Test
    void 会话沙箱子目录不会被当成知识文件() throws IOException {
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);
        service.ensureAgentDir(agentDir, 7L, "助手");

        String uuid = "22222222-3333-4444-5555-666666666666";
        Path sessionDir = service.createSessionWorkDir(agentDir, 7L, uuid);
        Files.writeString(sessionDir.resolve("产出.txt"), "某次会话的产出", StandardCharsets.UTF_8);

        String desc = service.describeAgentDir(agentDir, 7L);

        assertFalse(desc.contains(uuid), "会话目录属于各会话，不该混进知识库清单");
        assertFalse(desc.contains("某次会话的产出"), "别人的会话产出绝不能被注入");
    }

    // ------------------------------------------------------------------
    // 3. 复制：产物要落到「同一个」主目录，且能被上面那段注入读到
    // ------------------------------------------------------------------

    @Test
    void 会话产物复制后能被知识库注入读到() throws IOException {
        // 模拟：会话工作区里已有用户做出来的东西
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Files.writeString(ws.resolve("规范.md"), "必须包含结论与待办", StandardCharsets.UTF_8);

        // Agent 主目录建在同一个工作区下
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);
        service.ensureAgentDir(agentDir, 7L, "会议助手");

        int copied = service.copySessionFilesToAgentDir(agentDir, 7L, ws.toString());
        assertTrue(copied > 0, "应复制成功，实际：" + copied);

        // 关键断言：复制进来的文件必须和注入读的是同一个目录
        String desc = service.describeAgentDir(agentDir, 7L);
        assertTrue(desc.contains("规范.md"), "复制后的文件应可被注入读到");
        assertTrue(desc.contains("必须包含结论与待办"));
    }

    @Test
    void 复制不会把agent_workspaces自身的内容再套一层() throws IOException {
        Path ws = tempRoot.resolve("proj");
        Files.createDirectories(ws);
        Path agentDir = service.agentDirUnderSession(ws.toString(), 7L);
        service.ensureAgentDir(agentDir, 7L, "助手");
        Files.writeString(ws.resolve("note.md"), "work区自己的文件", StandardCharsets.UTF_8);

        service.copySessionFilesToAgentDir(agentDir, 7L, ws.toString());

        // 不该出现 agent_workspaces/agent_workspaces 这种自我嵌套
        assertFalse(
                Files.exists(agentDir.resolve("agent_workspaces")),
                "不该把 agent_workspaces 自己复制进主目录，实际：" + listAll(agentDir));
    }

    /** 列出目录下所有路径（断言失败时用于打印现场）。 */
    private List<String> listAll(Path dir) {
        try (var s = Files.walk(dir, 3)) {
            return s.map(p -> dir.relativize(p).toString())
                    .filter(x -> !x.isEmpty())
                    .toList();
        } catch (IOException e) {
            return List.of("<无法列出: " + e.getMessage() + ">");
        }
    }
}
