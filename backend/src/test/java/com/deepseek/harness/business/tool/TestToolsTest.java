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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 单元测试 / 功能测试工具测试：栈识别、命令选择优先级与实际执行汇总。
 *
 * <p>重点验证「识别不出时明确报错」而不是硬跑一条必然失败的命令——否则模型会把
 * 「环境问题」误判成「代码缺陷」，这是这类工具最容易造成误伤的地方。
 */
class TestToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final HarnessProperties properties = new HarnessProperties();

    private final UnitTestTool unitTest = new UnitTestTool(properties);

    private final FunctionalTestTool functionalTest = new FunctionalTestTool(properties);

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private void write(String relative, String content) throws Exception {
        Path file = tempDir.resolve(relative);
        Files.createDirectories(file.getParent() == null ? tempDir : file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    // ---- 栈识别 ----

    @Test
    void 识别maven项目() throws Exception {
        write("pom.xml", "<project/>");
        TestCommandSupport.Detected detected = TestCommandSupport.detect(tempDir, "unit");
        assertEquals("Maven", detected.stack());
        assertNotNull(detected.command());
        assertTrue(detected.command().contains("test"), detected.command());
    }

    @Test
    void maven项目无通用功能测试命令时明确提示() throws Exception {
        write("pom.xml", "<project/>");
        TestCommandSupport.Detected detected = TestCommandSupport.detect(tempDir, "functional");
        assertEquals("Maven", detected.stack());
        assertNull(detected.command(), "不应凭空给出功能测试命令");
        assertTrue(detected.note().contains("command"), detected.note());
    }

    @Test
    void 识别npm项目并优先使用已有脚本() throws Exception {
        write("package.json", "{\"scripts\":{\"test\":\"vitest run\",\"test:e2e\":\"playwright test\"}}");
        TestCommandSupport.Detected unit = TestCommandSupport.detect(tempDir, "unit");
        assertEquals("npm run test", unit.command());
        TestCommandSupport.Detected functional = TestCommandSupport.detect(tempDir, "functional");
        assertEquals("npm run test:e2e", functional.command());
    }

    @Test
    void 识别pnpm与yarn() throws Exception {
        write("package.json", "{\"scripts\":{\"test\":\"jest\"}}");
        write("pnpm-lock.yaml", "");
        assertEquals("pnpm run test", TestCommandSupport.detect(tempDir, "unit").command());

        Files.delete(tempDir.resolve("pnpm-lock.yaml"));
        write("yarn.lock", "");
        assertEquals("yarn run test", TestCommandSupport.detect(tempDir, "unit").command());
    }

    @Test
    void npm缺少测试脚本时明确提示而不是猜测() throws Exception {
        write("package.json", "{\"scripts\":{\"build\":\"vite build\"}}");
        TestCommandSupport.Detected detected = TestCommandSupport.detect(tempDir, "unit");
        assertEquals("Node/npm", detected.stack());
        assertNull(detected.command());
        assertTrue(detected.note().contains("command"), detected.note());
    }

    @Test
    void 识别gradle_python_go_rust与dotnet() throws Exception {
        write("build.gradle", "tasks.register('integrationTest')");
        assertEquals("Gradle", TestCommandSupport.detect(tempDir, "unit").stack());
        assertEquals("Gradle", TestCommandSupport.detect(tempDir, "functional").stack());

        Path gradle = tempDir.resolve("build.gradle");
        Files.delete(gradle);
        write("go.mod", "module x");
        assertEquals("Go", TestCommandSupport.detect(tempDir, "unit").stack());

        Files.delete(tempDir.resolve("go.mod"));
        write("Cargo.toml", "[package]");
        assertEquals("Rust", TestCommandSupport.detect(tempDir, "unit").stack());

        Files.delete(tempDir.resolve("Cargo.toml"));
        write("pyproject.toml", "[project]");
        assertEquals("Python", TestCommandSupport.detect(tempDir, "unit").stack());

        Files.delete(tempDir.resolve("pyproject.toml"));
        write("app.sln", "");
        assertEquals(".NET", TestCommandSupport.detect(tempDir, "unit").stack());
    }

    @Test
    void 无法识别项目类型时要求显式指定命令() {
        TestCommandSupport.Detected detected = TestCommandSupport.detect(tempDir, "unit");
        assertNull(detected.stack());
        assertNull(detected.command());
        assertTrue(detected.note().contains("command"), detected.note());
    }

    // ---- 工具执行 ----

    @Test
    void 未识别到命令时工具返回可读错误而不是空跑() throws Exception {
        ToolResult result = unitTest.execute(ctx(tempDir), json("{}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("command"), result.content());
    }

    @Test
    void 显式命令优先于自动识别() throws Exception {
        write("pom.xml", "<project/>");
        ToolResult result = unitTest.execute(ctx(tempDir), json("{\"command\":\"" + successCommand() + "\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains(successCommand()), result.content());
    }

    @Test
    void 成功命令汇总为通过() throws Exception {
        ToolResult result = unitTest.execute(ctx(tempDir), json("{\"command\":\"" + successCommand() + "\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("1/1 条命令成功"), result.content());
        assertTrue(result.content().contains("所有命令均通过"), result.content());
    }

    @Test
    void 失败命令汇总为失败并提示区分回归与环境问题() throws Exception {
        ToolResult result = unitTest.execute(ctx(tempDir), json("{\"command\":\"" + failCommand() + "\"}"));
        assertFalse(result.ok(), result.content());
        assertTrue(result.content().contains("0/1 条命令成功"), result.content());
        assertTrue(result.content().contains("回归"), result.content());
    }

    @Test
    void 功能测试支持多条命令顺序执行() throws Exception {
        String body = "{\"commands\":[\"" + successCommand() + "\",\"" + failCommand() + "\"]}";
        ToolResult result = functionalTest.execute(ctx(tempDir), json(body));
        assertFalse(result.ok());
        assertTrue(result.content().contains("1/2 条命令成功"), result.content());
        assertTrue(result.content().contains("功能测试"), result.content());
        // 功能测试要提醒副作用（会真实改动数据/环境）
        assertTrue(result.content().contains("测试环境"), result.content());
    }

    @Test
    void 命令数量超限时拒绝() throws Exception {
        StringBuilder sb = new StringBuilder("{\"commands\":[");
        for (int i = 0; i <= TestCommandSupport.MAX_COMMANDS; i++) {
            sb.append(i > 0 ? "," : "").append("\"").append(successCommand()).append("\"");
        }
        sb.append("]}");
        ToolResult result = functionalTest.execute(ctx(tempDir), json(sb.toString()));
        assertFalse(result.ok());
        assertTrue(result.content().contains("最多"), result.content());
    }

    @Test
    void 越界执行目录被拒绝() throws Exception {
        ToolResult result = unitTest.execute(ctx(tempDir), json("{\"command\":\"echo hi\",\"path\":\"../\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("超出工作区"), result.content());
    }

    @Test
    void 超时命令被终止并标注超时() throws Exception {
        ToolResult result =
                unitTest.execute(ctx(tempDir), json("{\"command\":\"" + sleepCommand() + "\",\"timeout_seconds\":1}"));
        assertFalse(result.ok(), result.content());
        assertTrue(result.content().contains("超时"), result.content());
    }

    @Test
    void 单条command参数支持换行拆分为多条() throws Exception {
        ToolResult result = functionalTest.execute(
                ctx(tempDir), json("{\"command\":\"" + successCommand() + "\\n" + successCommand() + "\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("2/2 条命令成功"), result.content());
    }

    // ---- 跨平台命令辅助 ----

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String successCommand() {
        return windows() ? "cmd /c echo ok" : "echo ok";
    }

    private static String failCommand() {
        return windows() ? "cmd /c exit 1" : "exit 1";
    }

    private static String sleepCommand() {
        // 用一个必定超过 1s 的命令验证超时分支（ping 在两类系统上都存在且有稳定耗时）
        return windows() ? "cmd /c ping -n 6 127.0.0.1 > nul" : "sleep 5";
    }

    /** 汇总结构应可机器读取（供后续判断）。 */
    @Test
    void 汇总结构包含通过失败与超时计数() {
        List<TestCommandSupport.CommandResult> results =
                List.of(new TestCommandSupport.CommandResult("a", 0, "", false, 1));
        var map = TestCommandSupport.toMap(results);
        assertEquals(1, map.get("total"));
        assertEquals(1L, map.get("passed"));
    }
}
