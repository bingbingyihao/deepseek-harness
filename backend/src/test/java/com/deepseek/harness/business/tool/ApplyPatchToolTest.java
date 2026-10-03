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

/** apply_patch 行为测试：全有或全无语义、同文件多编辑顺序、唯一性校验。 */
class ApplyPatchToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final ApplyPatchTool tool = new ApplyPatchTool();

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

    @Test
    void 跨文件多处编辑全部生效() throws Exception {
        Path a = write("a.txt", "hello world\n");
        Path b = write("b.txt", "foo bar\n");
        ToolResult result = tool.execute(
                ctx(tempDir),
                json("{\"edits\":[{\"path\":\"a.txt\",\"old_text\":\"hello\",\"new_text\":\"hi\"},"
                        + "{\"path\":\"b.txt\",\"old_text\":\"foo\",\"new_text\":\"baz\"}]}"));
        assertTrue(result.ok(), result.content());
        assertEquals("hi world\n", Files.readString(a, StandardCharsets.UTF_8));
        assertEquals("baz bar\n", Files.readString(b, StandardCharsets.UTF_8));
    }

    @Test
    void 同文件多编辑按数组顺序应用() throws Exception {
        Path a = write("a.txt", "one two three\n");
        ToolResult result = tool.execute(
                ctx(tempDir),
                json("{\"edits\":[{\"path\":\"a.txt\",\"old_text\":\"one\",\"new_text\":\"1\"},"
                        + "{\"path\":\"a.txt\",\"old_text\":\"two\",\"new_text\":\"2\"}]}"));
        assertTrue(result.ok(), result.content());
        assertEquals("1 2 three\n", Files.readString(a, StandardCharsets.UTF_8));
    }

    @Test
    void 任一处失败则整体不落盘() throws Exception {
        Path a = write("a.txt", "hello\n");
        Path b = write("b.txt", "foo\n");
        ToolResult result = tool.execute(
                ctx(tempDir),
                json("{\"edits\":[{\"path\":\"a.txt\",\"old_text\":\"hello\",\"new_text\":\"hi\"},"
                        + "{\"path\":\"b.txt\",\"old_text\":\"NOT_FOUND\",\"new_text\":\"x\"}]}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("未做任何改动"), result.content());
        // a.txt 也不能被改（全有或全无）
        assertEquals("hello\n", Files.readString(a, StandardCharsets.UTF_8));
        assertEquals("foo\n", Files.readString(b, StandardCharsets.UTF_8));
    }

    @Test
    void old_text不唯一时被拒绝() throws Exception {
        Path a = write("a.txt", "dup\ndup\n");
        ToolResult result = tool.execute(
                ctx(tempDir), json("{\"edits\":[{\"path\":\"a.txt\",\"old_text\":\"dup\",\"new_text\":\"x\"}]}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("多次"), result.content());
        assertEquals("dup\ndup\n", Files.readString(a, StandardCharsets.UTF_8));
    }

    @Test
    void 空数组与越界路径被拒绝() throws Exception {
        assertFalse(tool.execute(ctx(tempDir), json("{\"edits\":[]}")).ok());
        assertFalse(tool.execute(
                        ctx(tempDir),
                        json("{\"edits\":[{\"path\":\"../x.txt\",\"old_text\":\"a\",\"new_text\":\"b\"}]}"))
                .ok());
    }

    @Test
    void 目标文件不存在时报错且不改动其它文件() throws Exception {
        Path a = write("a.txt", "hello\n");
        ToolResult result = tool.execute(
                ctx(tempDir),
                json("{\"edits\":[{\"path\":\"a.txt\",\"old_text\":\"hello\",\"new_text\":\"hi\"},"
                        + "{\"path\":\"missing.txt\",\"old_text\":\"x\",\"new_text\":\"y\"}]}"));
        assertFalse(result.ok());
        assertEquals("hello\n", Files.readString(a, StandardCharsets.UTF_8));
    }
}
