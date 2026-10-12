package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 新增内置功能的注册、权限归类与行为测试。
 *
 * <p>权限归类是安全关键项：把会真实拉起进程/改动环境的工具归成只读，会让「只读」权限下
 * 也能执行测试命令（越权）；把只读工具归成写类，则会让只读模式下的安全检查被迫走审批。
 */
class BuiltinWorkflowToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final HarnessProperties properties = new HarnessProperties();

    private List<Tool> newTools() {
        return List.of(
                new SecurityScanTool(),
                new GitCommitCheckTool(properties),
                new UnitTestTool(properties),
                new FunctionalTestTool(properties),
                new BuiltinWorkflowTool());
    }

    private Tool byName(String name) {
        return newTools().stream()
                .filter(t -> t.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到工具: " + name));
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    @Test
    void 工具名唯一且schema合法() {
        Set<String> names = newTools().stream().map(Tool::name).collect(Collectors.toSet());
        assertEquals(newTools().size(), names.size(), "工具名必须唯一: " + names);
        for (Tool tool : newTools()) {
            assertNotNull(tool.description(), tool.name() + " 缺少描述");
            assertFalse(tool.description().isBlank(), tool.name() + " 描述为空");
            Map<String, Object> params = tool.parameters();
            assertEquals("object", params.get("type"), tool.name() + " 的 parameters.type 应为 object");
            assertNotNull(params.get("properties"), tool.name() + " 缺少 properties");
        }
    }

    /** 会拉起进程/改动环境的测试工具必须是 write：否则只读权限下也能执行命令。 */
    @Test
    void 执行进程的工具必须归为write类别() {
        for (String name : List.of("unit_test", "functional_test")) {
            assertEquals(ToolRegistry.CAP_WRITE, byName(name).capability(), name + " 应为 write 类别");
        }
    }

    /** 只读工具不得归为 write：只读权限下应能直接跑安全检查与提交检查。 */
    @Test
    void 只读工具不产生审批() {
        assertEquals(ToolRegistry.CAP_READ, byName("security_scan").capability());
        assertEquals(ToolRegistry.CAP_READ, byName("git_commit_check").capability());
        assertEquals(ToolRegistry.CAP_INFO, byName("builtin_workflow").capability());
    }

    private List<Tool> allBuiltinToolsForFilterCheck() {
        return List.of(
                new SecurityScanTool(),
                new GitCommitCheckTool(properties),
                new UnitTestTool(properties),
                new FunctionalTestTool(properties),
                new BuiltinWorkflowTool(),
                new WriteFileTool(),
                new DeletePathTool(),
                new RunCommandTool(null, properties));
    }

    @Test
    void 权限过滤不泄漏写工具() {
        ToolRegistry registry = new ToolRegistry(allBuiltinToolsForFilterCheck());
        Set<String> readOnly = registry
                .definitions(com.deepseek.harness.business.config.Permissions.capabilitiesFor(
                        com.deepseek.harness.business.config.Permissions.READ_ONLY))
                .stream()
                .map(def -> ((Map<?, ?>) def.get("function")).get("name").toString())
                .collect(Collectors.toSet());
        assertTrue(readOnly.contains("security_scan"));
        assertTrue(readOnly.contains("git_commit_check"));
        assertTrue(readOnly.contains("builtin_workflow"));
        assertFalse(readOnly.contains("unit_test"), "只读权限下不应暴露 unit_test");
        assertFalse(readOnly.contains("functional_test"), "只读权限下不应暴露 functional_test");
        assertFalse(readOnly.contains("write_file"));
        assertFalse(readOnly.contains("run_command"));
    }

    /** 只读工具不提供审批预览（它们不修改工作区）。 */
    @Test
    void 只读工具无审批预览() throws Exception {
        assertNull(byName("security_scan").preview(ctx(tempDir), json("{}")));
        assertNull(byName("git_commit_check").preview(ctx(tempDir), json("{}")));
        assertNull(byName("unit_test").preview(ctx(tempDir), json("{}")));
    }

    // ---- security_scan 行为 ----

    @Test
    void 安全检查能扫出问题并按级别报告() throws Exception {
        Files.createDirectories(tempDir.resolve("src"));
        Files.writeString(
                tempDir.resolve("src/App.java"),
                "class App {\n"
                        + "  private String password = \"hardcodedsecret123\";\n"
                        + "  void run(String id) { query(\"SELECT * FROM t WHERE id = \" + id); }\n"
                        + "}\n",
                StandardCharsets.UTF_8);
        // 文档里的示例密钥不应被当成漏洞
        Files.writeString(
                tempDir.resolve("README.md"), "示例：password = \"hardcodedsecret123\"\n", StandardCharsets.UTF_8);

        ToolResult result = byName("security_scan").execute(ctx(tempDir), json("{}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("SEC001"), result.content());
        assertTrue(result.content().contains("src/App.java"), result.content());
        // 文档文件被跳过：不应出现 README 的命中
        assertFalse(result.content().contains("README.md"), result.content());
        // 必须提示「命中不等于确认漏洞」，避免模型把规则命中当结论
        assertTrue(result.content().contains("不等同"), result.content());
    }

    @Test
    void 安全检查可限定规则与目录() throws Exception {
        Files.writeString(
                tempDir.resolve("a.java"), "String sql = \"select * from x where a=\" + a;\n", StandardCharsets.UTF_8);

        ToolResult onlySecrets = byName("security_scan").execute(ctx(tempDir), json("{\"rules\":[\"SEC001\"]}"));
        assertTrue(onlySecrets.ok(), onlySecrets.content());
        assertFalse(onlySecrets.content().contains("SEC003"), onlySecrets.content());

        ToolResult bad = byName("security_scan").execute(ctx(tempDir), json("{\"rules\":[\"SEC999\"]}"));
        assertFalse(bad.ok());
        assertTrue(bad.content().contains("SEC999"), bad.content());

        ToolResult missing = byName("security_scan").execute(ctx(tempDir), json("{\"path\":\"nope\"}"));
        assertFalse(missing.ok());
    }

    @Test
    void 安全检查越界路径被拒绝() throws Exception {
        ToolResult result = byName("security_scan").execute(ctx(tempDir), json("{\"path\":\"../\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("超出工作区"), result.content());
    }

    /** 低危默认不展示，显式打开后才出现。 */
    @Test
    void 低危默认不报告() throws Exception {
        Files.writeString(tempDir.resolve("a.java"), "// TODO: check security bypass\n", StandardCharsets.UTF_8);
        ToolResult defaults = byName("security_scan").execute(ctx(tempDir), json("{}"));
        assertTrue(defaults.ok(), defaults.content());
        assertFalse(defaults.content().contains("SEC017"), defaults.content());

        ToolResult all = byName("security_scan").execute(ctx(tempDir), json("{\"min_severity\":\"low\"}"));
        assertTrue(all.content().contains("SEC017"), all.content());
    }

    // ---- git_commit_check 行为 ----

    @Test
    void 非git仓库时提交检查给出可读错误() throws Exception {
        ToolResult result = byName("git_commit_check").execute(ctx(tempDir), json("{}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("git"), result.content());
    }

    @Test
    void 未绑定工作区时工具给出明确错误() throws Exception {
        ToolContext noRoot = new ToolContext(null, 1L, null);
        assertFalse(byName("security_scan").execute(noRoot, json("{}")).ok());
        assertFalse(byName("git_commit_check").execute(noRoot, json("{}")).ok());
        assertFalse(byName("unit_test").execute(noRoot, json("{}")).ok());
        assertFalse(byName("functional_test").execute(noRoot, json("{}")).ok());
    }

    // ---- builtin_workflow 行为 ----

    @Test
    void 能力总览列出全部功能与触发时机() throws Exception {
        ToolResult result = byName("builtin_workflow").execute(ctx(tempDir), json("{}"));
        assertTrue(result.ok(), result.content());
        for (String id : List.of(
                "security_check", "unit_test", "functional_test", "commit_check", "code_optimize", "security_fix")) {
            assertTrue(result.content().contains(id), "总览缺少 " + id + "：" + result.content());
        }
        assertTrue(result.content().contains("触发时机"), result.content());
    }

    @Test
    void 取playbook返回该功能详细步骤() throws Exception {
        ToolResult result = byName("builtin_workflow")
                .execute(ctx(tempDir), json("{\"action\":\"playbook\",\"id\":\"code_optimize\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("代码优化"), result.content());
        assertTrue(result.content().contains("执行要点"), result.content());
        assertTrue(result.content().contains("行为不变"), result.content());
    }

    @Test
    void playbook参数缺失或非法时给出可用取值() throws Exception {
        ToolResult noId = byName("builtin_workflow").execute(ctx(tempDir), json("{\"action\":\"playbook\"}"));
        assertFalse(noId.ok());
        assertTrue(noId.content().contains("security_check"), noId.content());

        ToolResult badId =
                byName("builtin_workflow").execute(ctx(tempDir), json("{\"action\":\"playbook\",\"id\":\"nope\"}"));
        assertFalse(badId.ok());
        assertTrue(badId.content().contains("未知"), badId.content());

        ToolResult badAction = byName("builtin_workflow").execute(ctx(tempDir), json("{\"action\":\"nope\"}"));
        assertFalse(badAction.ok());
        assertTrue(badAction.content().contains("action"), badAction.content());
    }

    // ---- 系统提示 ----

    @Test
    void 系统提示包含内置能力与不滥用约束() {
        String prompt = BuiltinWorkflows.systemPromptBlock();
        assertTrue(prompt.contains("安全"), prompt);
        assertTrue(prompt.contains("单元测试"), prompt);
        assertTrue(prompt.contains("功能测试"), prompt);
        assertTrue(prompt.contains("提交"), prompt);
        assertTrue(prompt.contains("代码优化"), prompt);
        assertTrue(prompt.contains("修复"), prompt);
        // 关键约束：默认不主动触发
        assertTrue(prompt.contains("默认不主动触发"), prompt);
        assertTrue(prompt.contains("用户明确要求"), prompt);
        // 每个功能都要写明触发时机
        assertEquals(BuiltinWorkflows.all().size(), prompt.split("触发时机：", -1).length - 1, "每个功能都应说明触发时机");
    }

    @Test
    void playbook指引覆盖全部能力且都有触发时机() {
        for (BuiltinWorkflows.Workflow workflow : BuiltinWorkflows.all()) {
            assertNotNull(workflow.trigger(), workflow.id());
            assertFalse(workflow.trigger().isBlank(), workflow.id() + " 缺少触发时机");
            assertFalse(workflow.summary().isBlank(), workflow.id() + " 缺少说明");
            assertFalse(workflow.guidance().isBlank(), workflow.id() + " 缺少执行要点");
            assertNotNull(BuiltinWorkflows.byId(workflow.id()));
        }
        // 代码优化与安全修复是「按流程由模型自主执行」，必须显式声明不依赖专用工具
        assertFalse(BuiltinWorkflows.byId("code_optimize").hasDedicatedTool());
        assertFalse(BuiltinWorkflows.byId("security_fix").hasDedicatedTool());
        assertTrue(BuiltinWorkflows.byId("security_check").hasDedicatedTool());
    }
}
