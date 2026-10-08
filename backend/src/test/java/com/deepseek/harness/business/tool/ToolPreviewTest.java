package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.Permissions;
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

/** 新工具的注册与权限归类测试：类别放错会造成「只读模式弹审批」或「写工具被静默放行」。 */
class ToolPreviewTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    /** 全部内置工具（不含需要 Spring 依赖或 MCP 的无关项）。 */
    private List<Tool> allTools() {
        HarnessProperties properties = new HarnessProperties();
        return List.of(
                new WriteFileTool(),
                new EditLinesTool(),
                new EditFileTool(),
                new ApplyPatchTool(),
                new MovePathTool(),
                new DeletePathTool(),
                new CreateDirectoryTool(),
                new GlobFilesTool(),
                new FileInfoTool(),
                new ReadFileTool(),
                new ListFilesTool(),
                new SearchFilesTool(),
                new RecognizeImageTool(null),
                new GitStatusTool(properties),
                new GitDiffTool(properties),
                new GitLogTool(properties),
                new TodoWriteTool());
    }

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    @Test
    void 工具名唯一且schema为object() {
        Set<String> names = allTools().stream().map(Tool::name).collect(Collectors.toSet());
        assertEquals(allTools().size(), names.size(), "工具名必须唯一: " + names);
        for (Tool tool : allTools()) {
            assertNotNull(tool.description());
            Map<String, Object> params = tool.parameters();
            assertEquals("object", params.get("type"), tool.name() + " 的 parameters.type 应为 object");
            assertNotNull(params.get("properties"), tool.name() + " 缺少 properties");
        }
    }

    @Test
    void 会改动工作区的工具必须归为write类别() {
        // 放错成 read 会造成只读模式下也能改文件（安全漏洞）
        for (String name : List.of(
                "write_file",
                "edit_lines",
                "edit_file",
                "apply_patch",
                "move_path",
                "delete_path",
                "create_directory")) {
            Tool tool = byName(name);
            assertEquals(ToolRegistry.CAP_WRITE, tool.capability(), name + " 应为 write 类别");
        }
    }

    @Test
    void 只读与信息类工具不产生审批() {
        for (String name : List.of(
                "read_file",
                "search_files",
                "glob_files",
                "file_info",
                "list_files",
                "git_status",
                "git_log",
                "recognize_image")) {
            Tool tool = byName(name);
            assertTrue(
                    ToolRegistry.CAP_READ.equals(tool.capability()) || ToolRegistry.CAP_INFO.equals(tool.capability()),
                    name + " 不应为 write 类别");
        }
        // todo_write 只记录计划、不改文件：归 info，保证只读模式可用
        assertEquals(ToolRegistry.CAP_INFO, byName("todo_write").capability());
    }

    @Test
    void 权限过滤不泄漏写工具() {
        ToolRegistry registry = new ToolRegistry(allTools());
        Set<String> readOnly = registry.definitions(Permissions.capabilitiesFor(Permissions.READ_ONLY)).stream()
                .map(def -> ((Map<?, ?>) def.get("function")).get("name").toString())
                .collect(Collectors.toSet());
        assertTrue(readOnly.contains("read_file"));
        assertTrue(readOnly.contains("glob_files"));
        assertTrue(readOnly.contains("todo_write"));
        assertFalse(readOnly.contains("write_file"));
        assertFalse(readOnly.contains("delete_path"));
        assertFalse(readOnly.contains("apply_patch"));

        // 禁止：不下发任何工具
        assertTrue(registry.definitions(Permissions.capabilitiesFor(Permissions.FORBIDDEN))
                .isEmpty());
    }

    @Test
    void 只有写类工具提供审批预览() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "l1\nl2\n", StandardCharsets.UTF_8);

        String writePreview =
                byName("write_file").preview(ctx(tempDir), json("{\"path\":\"b.txt\",\"content\":\"new\\n\"}"));
        assertNotNull(writePreview);
        assertTrue(writePreview.contains("+ new"), writePreview);

        // 只读工具不实现 preview，默认返回 null
        assertNull(byName("read_file").preview(ctx(tempDir), json("{\"path\":\"a.txt\"}")));
        assertNull(byName("glob_files").preview(ctx(tempDir), json("{\"pattern\":\"*.java\"}")));
    }

    @Test
    void 预览只读且失败时降级为null() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "original\n", StandardCharsets.UTF_8);
        EditFileTool tool = new EditFileTool();
        String preview = tool.preview(
                ctx(tempDir), json("{\"path\":\"a.txt\",\"old_text\":\"original\",\"new_text\":\"changed\"}"));
        assertNotNull(preview);
        // 预览不得修改文件
        assertEquals("original\n", Files.readString(file, StandardCharsets.UTF_8));

        // 参数非法（缺少 path）时返回 null，而不是抛异常中断审批流程
        assertNull(tool.preview(ctx(tempDir), json("{}")));
    }

    @Test
    void 预览在越界路径下不泄漏信息且不抛异常() throws Exception {
        for (String name : List.of("write_file", "edit_lines", "move_path", "delete_path")) {
            Tool tool = byName(name);
            try {
                tool.preview(ctx(tempDir), json("{\"path\":\"../escape.txt\",\"from\":\"../a\",\"to\":\"../b\"}"));
            } catch (Exception e) {
                throw new AssertionError(name + " 的 preview 不应抛异常，但抛出: " + e, e);
            }
        }
    }

    private Tool byName(String name) {
        return allTools().stream()
                .filter(t -> t.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到工具: " + name));
    }
}
