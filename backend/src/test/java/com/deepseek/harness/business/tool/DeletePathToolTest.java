package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** delete_path / move_path / create_directory 的边界测试：空目录、递归开关、根目录保护。 */
class DeletePathToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final DeletePathTool deleteTool = new DeletePathTool();
    private final MovePathTool moveTool = new MovePathTool();
    private final CreateDirectoryTool mkdirTool = new CreateDirectoryTool();

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    @Test
    void 删除文件() throws Exception {
        Path file = tempDir.resolve("f.txt");
        Files.writeString(file, "x", StandardCharsets.UTF_8);
        ToolResult result = deleteTool.execute(ctx(tempDir), json("{\"path\":\"f.txt\"}"));
        assertTrue(result.ok(), result.content());
        assertFalse(Files.exists(file));
    }

    @Test
    void 空目录可直接删除() throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("empty"));
        ToolResult result = deleteTool.execute(ctx(tempDir), json("{\"path\":\"empty\"}"));
        assertTrue(result.ok(), result.content());
        assertFalse(Files.exists(dir));
    }

    @Test
    void 非空目录需显式recursive() throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("full"));
        Files.writeString(dir.resolve("inner.txt"), "x", StandardCharsets.UTF_8);
        ToolResult denied = deleteTool.execute(ctx(tempDir), json("{\"path\":\"full\"}"));
        assertFalse(denied.ok());
        assertTrue(denied.content().contains("recursive"), denied.content());
        assertTrue(Files.exists(dir.resolve("inner.txt")));

        ToolResult ok = deleteTool.execute(ctx(tempDir), json("{\"path\":\"full\",\"recursive\":true}"));
        assertTrue(ok.ok(), ok.content());
        assertFalse(Files.exists(dir));
    }

    @Test
    void 拒绝删除工作区根目录() throws Exception {
        ToolResult result = deleteTool.execute(ctx(tempDir), json("{\"path\":\".\"}"));
        assertFalse(result.ok());
        assertTrue(Files.exists(tempDir));
    }

    @Test
    void 删除不存在的路径报错() throws Exception {
        assertFalse(deleteTool
                .execute(ctx(tempDir), json("{\"path\":\"nope.txt\"}"))
                .ok());
    }

    @Test
    void 预览提示递归风险() throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("full"));
        Files.writeString(dir.resolve("inner.txt"), "x", StandardCharsets.UTF_8);
        String preview = deleteTool.preview(ctx(tempDir), json("{\"path\":\"full\"}"));
        assertNotNull(preview);
        assertTrue(preview.contains("会被拒绝"), preview);
    }

    @Test
    void 重命名文件() throws Exception {
        Path file = tempDir.resolve("old.txt");
        Files.writeString(file, "content", StandardCharsets.UTF_8);
        ToolResult result = moveTool.execute(ctx(tempDir), json("{\"from\":\"old.txt\",\"to\":\"new.txt\"}"));
        assertTrue(result.ok(), result.content());
        assertFalse(Files.exists(file));
        assertEquals("content", Files.readString(tempDir.resolve("new.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void 移动到子目录时自动建父目录() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "x", StandardCharsets.UTF_8);
        ToolResult result = moveTool.execute(ctx(tempDir), json("{\"from\":\"a.txt\",\"to\":\"deep/dir/a.txt\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(Files.exists(tempDir.resolve("deep/dir/a.txt")));
    }

    @Test
    void 目标已存在时默认拒绝且内容不变() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "A", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("b.txt"), "B", StandardCharsets.UTF_8);
        ToolResult result = moveTool.execute(ctx(tempDir), json("{\"from\":\"a.txt\",\"to\":\"b.txt\"}"));
        assertFalse(result.ok());
        assertEquals("B", Files.readString(tempDir.resolve("b.txt"), StandardCharsets.UTF_8));
        assertTrue(Files.exists(tempDir.resolve("a.txt")));
    }

    @Test
    void 目录不能覆盖同名文件() throws Exception {
        Files.createDirectory(tempDir.resolve("dir"));
        Files.writeString(tempDir.resolve("target.txt"), "x", StandardCharsets.UTF_8);
        ToolResult result =
                moveTool.execute(ctx(tempDir), json("{\"from\":\"dir\",\"to\":\"target.txt\",\"overwrite\":true}"));
        assertFalse(result.ok());
    }

    @Test
    void 创建多级目录且幂等() throws Exception {
        ToolResult first = mkdirTool.execute(ctx(tempDir), json("{\"path\":\"x/y/z\"}"));
        assertTrue(first.ok(), first.content());
        assertTrue(Files.isDirectory(tempDir.resolve("x/y/z")));
        ToolResult second = mkdirTool.execute(ctx(tempDir), json("{\"path\":\"x/y/z\"}"));
        assertTrue(second.ok(), second.content());
        assertTrue(second.content().contains("已存在"), second.content());
    }

    @Test
    void 同名文件存在时不能建目录() throws Exception {
        Files.writeString(tempDir.resolve("conflict"), "x", StandardCharsets.UTF_8);
        ToolResult result = mkdirTool.execute(ctx(tempDir), json("{\"path\":\"conflict\"}"));
        assertFalse(result.ok());
    }
}
