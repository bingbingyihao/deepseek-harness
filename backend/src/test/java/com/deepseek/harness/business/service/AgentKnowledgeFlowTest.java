package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
 * 新方案的完整链路：知识库 → 会话沙箱 → 提示词。
 *
 * <h2>守的是用户提出的三件事</h2>
 *
 * <ol>
 *   <li><b>主会话的文件要复制过去</b>：转出 Agent 时，源会话的产物进知识库
 *       （{@code copyIntoKnowledge}）；</li>
 *   <li><b>会话沙箱要能拿到那些产物</b>，否则模型看得见脚本却执行不了
 *       ——开新会话时知识库文件被复制进沙箱（{@code createSessionDir}）；</li>
 *   <li><b>沙箱要有初始提示词</b>，让 Agent 知道自己是干啥的、怎么干
 *       ——注入「你是谁 / 你的工作目录 / 知识库正文」三段。</li>
 * </ol>
 *
 * <h2>为什么这三件事必须一起测</h2>
 *
 * <p>任意一环断掉，效果都是「Agent 什么都不会」：只复制不注入 → 模型不知道有脚本；
 * 只注入不复制 → 模型知道脚本名却执行不了；提示词不点明「工作目录里有现成脚本」→
 * 模型只把内容当背景读，仍会从头瞎猜。因此这里按真实链路串起来断言。
 */
class AgentKnowledgeFlowTest {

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
    // 1. 主会话产物 → 知识库
    // ------------------------------------------------------------------

    @Test
    void 源会话的产物可以复制进知识库() throws IOException {
        // 模拟用户在一个普通会话里做出的东西
        Path srcSession = tempRoot.resolve("my-project");
        Files.createDirectories(srcSession);
        Files.writeString(srcSession.resolve("build.sh"), "#!/bin/sh\\necho built\\n", StandardCharsets.UTF_8);
        Files.writeString(srcSession.resolve("规范.md"), "必须包含结论", StandardCharsets.UTF_8);

        int copied = service.copyIntoKnowledge(1L, srcSession.toString());

        assertTrue(copied >= 2, "两个文件都应被复制，实际：" + copied);
        Path knowledge = service.agentDir(1L);
        assertTrue(Files.exists(knowledge.resolve("build.sh")));
        assertTrue(Files.exists(knowledge.resolve("规范.md")));
    }

    @Test
    void 复制不会把知识库自身搬进自己() throws IOException {
        Path knowledge = service.agentDir(1L);
        Files.createDirectories(knowledge);
        Files.writeString(knowledge.resolve("a.md"), "x", StandardCharsets.UTF_8);

        // 拿知识库的父目录当源（模拟「Agent 目录被当成来源」的误配）
        service.copyIntoKnowledge(1L, service.rootDir().toString());

        // 不该出现 agent-1/agent-1 这种自我嵌套
        assertFalse(Files.exists(knowledge.resolve("agent-1")), "知识库不该把自己搬进自己");
    }

    // ------------------------------------------------------------------
    // 2. 知识库 → 会话沙箱（这是「脚本能被执行」的前提）
    // ------------------------------------------------------------------

    @Test
    void 开新会话时知识库文件被复制进沙箱() throws IOException {
        service.ensureAgentDir(1L, "构建助手");
        Path knowledge = service.agentDir(1L);
        Files.writeString(knowledge.resolve("build.sh"), "#!/bin/sh\\necho built\\n", StandardCharsets.UTF_8);

        String uuid = "11111111-2222-3333-4444-555555555555";
        Path session = service.createSessionDir(uuid, 1L);

        // 关键断言：脚本真的进了沙箱 → 模型可以 run_command 执行它
        Path copied = session.resolve("build.sh");
        assertTrue(Files.exists(copied), "脚本必须被复制进会话沙箱，否则模型执行不了");
        assertEquals("#!/bin/sh\\necho built\\n", Files.readString(copied, StandardCharsets.UTF_8));
    }

    @Test
    void 沙箱与知识库是两份独立副本() throws IOException {
        service.ensureAgentDir(1L, "助手");
        Path knowledge = service.agentDir(1L);
        Files.writeString(knowledge.resolve("script.py"), "print(1)", StandardCharsets.UTF_8);

        String uuid = "22222222-3333-4444-5555-666666666666";
        Path session = service.createSessionDir(uuid, 1L);

        // 在沙箱里改脚本，不该影响知识库（否则一个会话的改动会污染所有会话）
        Files.writeString(session.resolve("script.py"), "print(2)", StandardCharsets.UTF_8);
        assertEquals("print(1)", Files.readString(knowledge.resolve("script.py")));
    }

    @Test
    void 会话沙箱不在知识库内部() {
        String uuid = "33333333-4444-5555-6666-777777777777";
        Path session = service.createSessionDir(uuid, null);
        Path knowledge = service.agentDir(1L);

        // 上一版把沙箱塞进知识库（agent-1/{uuid}），导致注入时把会话产出也当成知识
        assertFalse(session.startsWith(knowledge), "会话沙箱不该嵌在知识库里");
        assertTrue(session.startsWith(service.rootDir()));
    }

    // ------------------------------------------------------------------
    // 3. 知识库内容 → 提示词（模型看得见）
    // ------------------------------------------------------------------

    @Test
    void 知识库描述包含清单与正文() throws IOException {
        service.ensureAgentDir(1L, "构建助手");
        Path knowledge = service.agentDir(1L);
        Files.writeString(knowledge.resolve("build.sh"), "#!/bin/sh\\nnpm run build\\n", StandardCharsets.UTF_8);

        String desc = service.describeAgentDir(1L);

        assertTrue(desc.contains("build.sh"), "应列出脚本名");
        assertTrue(desc.contains("npm run build"), "应注入脚本正文（否则模型不知道怎么用）");
    }

    @Test
    void 知识库为空时返回空串而不是null() {
        assertEquals("", service.describeAgentDir(999L));
        assertEquals("", service.describeAgentDir(null));
    }

    // ------------------------------------------------------------------
    // 4. 端到端：一条完整链路
    // ------------------------------------------------------------------

    @Test
    void 端到端_产物进知识库再进沙箱且能被提示词描述() throws IOException {
        // ① 用户在一个会话里做出脚本
        Path src = tempRoot.resolve("proj");
        Files.createDirectories(src);
        Files.writeString(src.resolve("deploy.sh"), "#!/bin/sh\\nkubectl apply -f .\\n", StandardCharsets.UTF_8);

        // ② 转出 Agent：产物复制进知识库
        service.ensureAgentDir(7L, "部署助手");
        int copied = service.copyIntoKnowledge(7L, src.toString());
        assertTrue(copied > 0, "产物应进知识库");

        // ③ 提示词能看到它
        String desc = service.describeAgentDir(7L);
        assertTrue(desc.contains("deploy.sh"));
        assertTrue(desc.contains("kubectl apply"), "正文要进去，模型才知道这个脚本干什么");

        // ④ 开新会话：脚本进沙箱，可以执行
        String uuid = "44444444-5555-6666-7777-888888888888";
        Path session = service.createSessionDir(uuid, 7L);
        assertTrue(Files.exists(session.resolve("deploy.sh")), "脚本必须落在沙箱里才能被执行");

        // ⑤ 沙箱即工作目录：模型用它作为 root 就能直接跑 ./deploy.sh
        assertEquals(session, service.sessionDir(uuid));
    }

    // ------------------------------------------------------------------
    // 5. 安全边界
    // ------------------------------------------------------------------

    @Test
    void 拒绝从文件系统根复制() {
        int copied = service.copyIntoKnowledge(1L, "/");
        assertEquals(0, copied, "整盘复制属于误配，必须拒绝");
    }

    @Test
    void 拒绝从用户主目录复制() {
        int copied = service.copyIntoKnowledge(1L, System.getProperty("user.home"));
        assertEquals(0, copied, "家目录含凭据，必须拒绝");
    }

    @Test
    void 允许从应用自己的数据目录复制() throws IOException {
        // 临时会话的产物就在 data/temp_dir 下，这是最常见的来源
        Path tempSession = tempRoot.resolve("data").resolve("temp_dir").resolve("abc");
        Files.createDirectories(tempSession);
        Files.writeString(tempSession.resolve("out.md"), "产出", StandardCharsets.UTF_8);

        int copied = service.copyIntoKnowledge(1L, tempSession.toString());

        assertTrue(copied > 0, "应用自己的 temp_dir 必须允许，否则临时会话转 Agent 永远复制不到东西");
    }

    @Test
    void 非法会话uuid被拒绝() {
        for (String bad : new String[] {"..", "../x", "not-a-uuid", ""}) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    RuntimeException.class, () -> service.createSessionDir(bad, null), "应拒绝: " + bad);
        }
    }

    @Test
    void Agent名称为空时README仍可生成() throws IOException {
        Path dir = service.ensureAgentDir(1L, null);

        assertNotNull(dir);
        assertTrue(Files.exists(dir.resolve("README.md")));
    }
}
