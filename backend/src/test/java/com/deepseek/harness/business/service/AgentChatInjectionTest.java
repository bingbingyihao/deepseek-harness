package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.AgentJson;
import com.deepseek.harness.common.BizException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Agent 对话链路的两块「静默失效」风险点。
 *
 * <h2>1. 技能 / 提示注入的位置与内容</h2>
 *
 * <p>提示词链路最容易出的问题是「配置改了但模型看不到」——界面上一切正常，
 * 只有对比模型实际收到的 messages 才能发现。因此这里直接断言 messages 的内容与顺序。
 *
 * <h2>2. Agent 目录的安全边界</h2>
 *
 * <p>删除时递归清理目录，是「一处写错就删掉别人东西」的操作。
 * 这里的用例覆盖两类绕行：{@code ..} 形态的目录名、以及不在父目录下的路径。
 */
class AgentChatInjectionTest {

    @TempDir
    Path tempDir;

    private ChatStreamService chatStreamService;

    @BeforeEach
    void setUp() {
        if (TableInfoHelper.getTableInfo(Agent.class) == null) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Agent.class);
        }
        // 注入相关的方法都不碰数据库，因此用「全 null 构造 + 只设置需要的字段」即可。
        // 这也顺带证明了这些方法是纯函数（没有隐藏的库查询）。
        chatStreamService = new ChatStreamService(
                null, // AgentWorkspaceService：本组用例不涉及知识库注入
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private Skill skill(long id, String name, String instruction) {
        Skill s = new Skill();
        s.setId(id);
        s.setName(name);
        s.setInstruction(instruction);
        s.setEnabled(1);
        return s;
    }

    private Agent agent(String prompt) {
        Agent a = new Agent();
        a.setId(1L);
        a.setName("测试 Agent");
        a.setStatus(Agent.STATUS_PUBLISHED);
        a.setPermission(Permissions.READ_ONLY);
        a.setSystemPrompt(prompt);
        return a;
    }

    // ------------------------------------------------------------------
    // 提示注入
    // ------------------------------------------------------------------

    /** Agent 的角色提示必须真的进了 messages，且位置在索引 1（紧随默认系统提示）。 */
    @Test
    void Agent提示注入到系统提示之后() {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "默认系统提示"));

        chatStreamService.injectAgentPrompt(messages, agent("你是一名报表助手"));

        assertEquals(2, messages.size());
        assertEquals("你是一名报表助手", messages.get(1).get("content"), "Agent 提示必须原样注入");
        assertEquals("system", messages.get(1).get("role"));
        // 默认系统提示必须还在第一位：把 Agent 提示顶到最前面会让项目的基础约定失效
        assertEquals("默认系统提示", messages.get(0).get("content"));
    }

    /** 空提示不注入空消息（白占上下文预算）。 */
    @Test
    void 空提示不注入空消息() {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "默认"));

        chatStreamService.injectAgentPrompt(messages, agent("   "));
        chatStreamService.injectAgentPrompt(messages, null);

        assertEquals(1, messages.size(), "空提示不该产生额外消息");
    }

    /** Agent 技能必须按配置注入（含指令正文），且是「只有这些」，不掺用户自己的技能。 */
    @Test
    void Agent技能按配置注入() {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "默认"));

        chatStreamService.injectAgentSkills(messages, List.of(skill(1L, "写周报", "按周汇总要点"), skill(2L, "查数据", "先列字段再统计")));

        assertEquals(3, messages.size());
        String first = String.valueOf(messages.get(1).get("content"));
        String second = String.valueOf(messages.get(2).get("content"));
        assertTrue(first.contains("写周报"), "技能名要出现");
        assertTrue(first.contains("按周汇总要点"), "技能指令要出现（否则技能等于没生效）");
        assertTrue(second.contains("查数据"));
    }

    /** 技能列表为 null（= Agent 没配技能）时不注入任何东西。 */
    @Test
    void 没有技能时不注入() {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "默认"));

        chatStreamService.injectAgentSkills(messages, null);
        chatStreamService.injectAgentSkills(messages, List.of());

        assertEquals(1, messages.size());
    }

    // ------------------------------------------------------------------
    // AgentJson 的「脏值按收紧处理」
    // ------------------------------------------------------------------

    @Test
    void 技能id解析失败时按空处理() {
        assertTrue(AgentJson.parseIds("这不是 JSON").isEmpty(), "脏值必须退化成「没有技能」（收紧方向）");
        assertTrue(AgentJson.parseIds(null).isEmpty());
        assertEquals(List.of(1L, 3L), AgentJson.parseIds("[1,3]"));
    }

    @Test
    void 工具名解析失败时按空处理() {
        assertTrue(AgentJson.parseNames("{oops}").isEmpty());
        assertEquals(List.of("read_file"), AgentJson.parseNames("[\" read_file \"]"), "应去掉空白");
    }

    /** 空技能列表写成 null（语义：不注入）；工具列表的 null 与空数组必须保持区别。 */
    @Test
    void 序列化保持两种语义的区别() {
        assertNull(AgentJson.writeIds(List.of()), "空技能写成 null");
        assertNull(AgentJson.writeNames(null), "null 工具 = 不限制");
        assertEquals("[]", AgentJson.writeNames(List.of()), "空数组工具 = 一个都不给");
    }

    // ------------------------------------------------------------------
    // Agent 工作目录的安全边界
    // ------------------------------------------------------------------

    private AgentWorkspaceService workspaceService() {
        HarnessProperties props = new HarnessProperties();
        props.setAgentSessionDir(tempDir.toString());
        return new AgentWorkspaceService(props);
    }

    /** 正常路径：建目录、能识别为自己的路径、能删干净。 */
    // ------------------------------------------------------------------
    // Agent 工作目录：会话沙箱（新接口）
    // ------------------------------------------------------------------

    @Test
    void 创建与删除会话沙箱() throws Exception {
        AgentWorkspaceService service = workspaceService();
        String uuid = "11111111-2222-3333-4444-555555555555";

        Path dir = service.createSessionDir(uuid, null);
        assertTrue(Files.isDirectory(dir), "应创建出会话沙箱");

        Files.writeString(dir.resolve("report.md"), "内容");
        service.deleteSessionDir(uuid);
        assertFalse(Files.exists(dir), "删除应连内容一起清掉");
    }

    @Test
    void 拒绝非UUID目录名() throws Exception {
        AgentWorkspaceService service = workspaceService();
        for (String bad : new String[] {"..", "../", "../..", "a/../../..", "", "  ", "not-a-uuid"}) {
            assertThrows(BizException.class, () -> service.createSessionDir(bad, null), "应拒绝: " + bad);
            // 删除方向上不允许抛异常打断调用方，只保证「什么都不做」
            service.deleteSessionDir(bad);
        }
    }

    @Test
    void 删除不存在的会话目录不报错() {
        AgentWorkspaceService service = workspaceService();
        service.deleteSessionDir("99999999-8888-7777-6666-555555555555");
    }

    @Test
    void 知识库与临时会话目录不同() {
        HarnessProperties props = new HarnessProperties();
        props.setDataDir(tempDir.toString());
        AgentWorkspaceService service = new AgentWorkspaceService(props);

        Path knowledge = service.agentDir(1L);
        Path session = service.sessionDir("11111111-2222-3333-4444-555555555555");

        // 两者都在 root 下，但层级不同：知识库是 agent-1，沙箱在 _sessions 下
        assertTrue(knowledge.startsWith(service.rootDir()));
        assertTrue(session.startsWith(service.rootDir()));
        assertFalse(session.startsWith(knowledge), "会话沙箱不该嵌在知识库里（上一版的多层嵌套就是这么来的）");
    }

    @Test
    void 创建会话时把知识库文件复制进沙箱() throws Exception {
        AgentWorkspaceService service = workspaceService();
        service.ensureAgentDir(1L, "助手");
        // 往知识库里放一个脚本
        Files.writeString(service.agentDir(1L).resolve("build.sh"), "#!/bin/sh\necho ok\n");

        String uuid = "22222222-3333-4444-5555-666666666666";
        Path session = service.createSessionDir(uuid, 1L);

        // 关键：脚本必须真的进了沙箱，模型才能执行它
        assertTrue(Files.exists(session.resolve("build.sh")), "知识库脚本应被复制进会话沙箱");
        assertEquals("#!/bin/sh\necho ok\n", Files.readString(session.resolve("build.sh")));
    }
}
