package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** write_file 行为测试：新建/覆盖语义、二进制与目录拒绝、原子写不残留临时文件。 */
class WriteFileToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final WriteFileTool tool = new WriteFileTool();

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private com.fasterxml.jackson.databind.JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    @Test
    void 可创建带中文内容的新文件并自动建父目录() throws Exception {
        ToolResult result = tool.execute(ctx(tempDir), json("{\"path\":\"a/b/新文件.txt\",\"content\":\"你好\\n世界\\n\"}"));
        assertTrue(result.ok(), result.content());
        Path file = tempDir.resolve("a/b/新文件.txt");
        assertEquals("你好\n世界\n", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void 目标已存在时默认拒绝() throws Exception {
        Path file = tempDir.resolve("exist.txt");
        Files.writeString(file, "old", StandardCharsets.UTF_8);
        ToolResult result = tool.execute(ctx(tempDir), json("{\"path\":\"exist.txt\",\"content\":\"new\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("已存在"), result.content());
        // 原内容必须保持不变
        assertEquals("old", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void 显式overwrite可覆盖() throws Exception {
        Path file = tempDir.resolve("exist.txt");
        Files.writeString(file, "old", StandardCharsets.UTF_8);
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"exist.txt\",\"content\":\"new\",\"overwrite\":true}"));
        assertTrue(result.ok(), result.content());
        assertEquals("new", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void 覆盖二进制文件被拒绝() throws Exception {
        Path file = tempDir.resolve("bin.dat");
        byte[] raw = new byte[32];
        raw[3] = 0;
        Files.write(file, raw);
        ToolResult result =
                tool.execute(ctx(tempDir), json("{\"path\":\"bin.dat\",\"content\":\"x\",\"overwrite\":true}"));
        assertFalse(result.ok());
        // 原二进制内容不得被写坏
        assertEquals(32, Files.size(file));
    }

    @Test
    void 越界路径被拒绝() throws Exception {
        ToolResult result = tool.execute(ctx(tempDir), json("{\"path\":\"../outside.txt\",\"content\":\"x\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("超出工作区"), result.content());
    }

    @Test
    void 写入后不残留临时文件() throws Exception {
        tool.execute(ctx(tempDir), json("{\"path\":\"clean.txt\",\"content\":\"data\"}"));
        try (var stream = Files.list(tempDir)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().startsWith(".dsh-")), "不应残留 .dsh- 临时文件");
        }
    }

    @Test
    void 缺少content参数时报错() throws Exception {
        ToolResult result = tool.execute(ctx(tempDir), json("{\"path\":\"x.txt\"}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("content"), result.content());
    }

    @Test
    void 预览给出新建与覆盖提示() throws Exception {
        String created = tool.preview(ctx(tempDir), json("{\"path\":\"p.txt\",\"content\":\"a\\nb\\n\"}"));
        assertNotNull(created);
        assertTrue(created.contains("新建文件"), created);
        assertTrue(created.contains("+ a"), created);
    }
}
