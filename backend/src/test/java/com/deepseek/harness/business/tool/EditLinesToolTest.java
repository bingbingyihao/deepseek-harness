package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** edit_lines 行为测试：四种模式、1-based 闭区间语义、CRLF 保持、行号越界自纠提示。 */
class EditLinesToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final EditLinesTool tool = new EditLinesTool();

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private Path write(String name, String content) throws Exception {
        Path file = tempDir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private String read(Path file) throws Exception {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    void 替换单行() throws Exception {
        Path file = write("a.txt", "l1\nl2\nl3\n");
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":2,\"new_text\":\"X\"}"));
        assertTrue(result.ok(), result.content());
        assertEquals("l1\nX\nl3\n", read(file));
    }

    @Test
    void 替换多行闭区间() throws Exception {
        Path file = write("a.txt", "l1\nl2\nl3\nl4\n");
        ToolResult result = tool.execute(
                ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":2,\"end_line\":3,\"new_text\":\"X\\nY\"}"));
        assertTrue(result.ok(), result.content());
        assertEquals("l1\nX\nY\nl4\n", read(file));
    }

    @Test
    void 删除行() throws Exception {
        Path file = write("a.txt", "l1\nl2\nl3\nl4\n");
        ToolResult result = tool.execute(
                ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":2,\"end_line\":3,\"mode\":\"delete\"}"));
        assertTrue(result.ok(), result.content());
        assertEquals("l1\nl4\n", read(file));
    }

    @Test
    void 在指定行前后插入() throws Exception {
        Path file = write("a.txt", "l1\nl2\n");
        ToolResult before = tool.execute(
                ctx(tempDir),
                json("{\"path\":\"a.txt\",\"start_line\":1,\"mode\":\"insert_before\",\"new_text\":\"head\"}"));
        assertTrue(before.ok(), before.content());
        assertEquals("head\nl1\nl2\n", read(file));

        ToolResult after = tool.execute(
                ctx(tempDir),
                json("{\"path\":\"a.txt\",\"start_line\":2,\"mode\":\"insert_after\",\"new_text\":\"tail\"}"));
        assertTrue(after.ok(), after.content());
        assertEquals("head\nl1\ntail\nl2\n", read(file));
    }

    @Test
    void 保持CRLF行尾符且新内容适配() throws Exception {
        Path file = write("crlf.txt", "l1\r\nl2\r\nl3\r\n");
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"crlf.txt\",\"start_line\":2,\"new_text\":\"X\\nY\"}"));
        assertTrue(result.ok(), result.content());
        // 原 CRLF 保持不变，新内容的 LF 也被转成 CRLF（整文件不出现孤立 LF）
        assertEquals("l1\r\nX\r\nY\r\nl3\r\n", read(file));
    }

    @Test
    void 保留无尾换行的文件风格() throws Exception {
        Path file = write("noeol.txt", "l1\nl2");
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"noeol.txt\",\"start_line\":1,\"new_text\":\"X\"}"));
        assertTrue(result.ok(), result.content());
        assertEquals("X\nl2", read(file));
    }

    @Test
    void 行号越界时给出总行数() throws Exception {
        write("a.txt", "l1\nl2\nl3\n");
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":99,\"new_text\":\"X\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("共 3 行"), result.content());
    }

    @Test
    void end_line小于start_line被拒绝() throws Exception {
        write("a.txt", "l1\nl2\n");
        ToolResult result = tool.execute(
                ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":2,\"end_line\":1,\"new_text\":\"X\"}"));
        assertFalse(result.ok());
    }

    @Test
    void 非法mode被拒绝() throws Exception {
        write("a.txt", "l1\n");
        ToolResult result = tool.execute(
                ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":1,\"mode\":\"append\",\"new_text\":\"X\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("mode"), result.content());
    }

    @Test
    void 越界路径被拒绝() throws Exception {
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"../x.txt\",\"start_line\":1,\"new_text\":\"X\"}"));
        assertFalse(result.ok());
    }

    @Test
    void 预览不修改文件() throws Exception {
        Path file = write("a.txt", "l1\nl2\n");
        String preview = tool.preview(ctx(tempDir), json("{\"path\":\"a.txt\",\"start_line\":1,\"new_text\":\"X\"}"));
        assertTrue(preview != null && preview.contains("- l1") && preview.contains("+ X"), String.valueOf(preview));
        assertEquals("l1\nl2\n", read(file));
    }
}
