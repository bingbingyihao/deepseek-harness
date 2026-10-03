package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** read_file 行号/分页、search_files 行号上下文、glob_files 通配符的核心行为测试。 */
class SearchFilesToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final SearchFilesTool searchTool = new SearchFilesTool();
    private final ReadFileTool readTool = new ReadFileTool();
    private final GlobFilesTool globTool = new GlobFilesTool();

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    private JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    private void write(String name, String content) throws Exception {
        Path file = tempDir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    @Test
    void 读取默认带行号() throws Exception {
        write("a.txt", "l1\nl2\nl3\n");
        ToolResult result = readTool.execute(ctx(tempDir), json("{\"path\":\"a.txt\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("1 | l1"), result.content());
        assertTrue(result.content().contains("3 | l3"), result.content());
    }

    @Test
    void 分页读取与剩余提示() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            sb.append("line").append(i).append('\n');
        }
        write("big.txt", sb.toString());
        ToolResult result = readTool.execute(ctx(tempDir), json("{\"path\":\"big.txt\",\"offset\":3,\"limit\":2}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("3 | line3"), result.content());
        assertTrue(result.content().contains("4 | line4"), result.content());
        assertFalse(result.content().contains("5 | line5"), result.content());
        assertTrue(result.content().contains("还有 6 行"), result.content());
    }

    @Test
    void 可关闭行号() throws Exception {
        write("a.txt", "l1\n");
        ToolResult result = readTool.execute(ctx(tempDir), json("{\"path\":\"a.txt\",\"with_line_numbers\":false}"));
        assertTrue(result.ok(), result.content());
        assertFalse(result.content().contains("1 | "), result.content());
    }

    @Test
    void offset越界时提示总行数() throws Exception {
        write("a.txt", "l1\nl2\n");
        ToolResult result = readTool.execute(ctx(tempDir), json("{\"path\":\"a.txt\",\"offset\":50}"));
        assertFalse(result.ok());
        assertTrue(result.content().contains("共 2 行"), result.content());
    }

    @Test
    void 搜索返回行号与上下文() throws Exception {
        write("src/app.js", "const a = 1\nconst target = 2\nconst b = 3\n");
        ToolResult result = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"target\",\"context\":1}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("src/app.js"), result.content());
        assertTrue(result.content().contains("2: const target = 2"), result.content());
        // context=1 应带上前后各一行
        assertTrue(result.content().contains("1: const a = 1"), result.content());
        assertTrue(result.content().contains("3: const b = 3"), result.content());
    }

    @Test
    void include可限定文件类型() throws Exception {
        write("keep.java", "marker\n");
        write("skip.js", "marker\n");
        ToolResult result = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"marker\",\"include\":\"*.java\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("keep.java"), result.content());
        assertFalse(result.content().contains("skip.js"), result.content());
    }

    @Test
    void exclude可排除文件() throws Exception {
        write("a.js", "marker\n");
        write("a.min.js", "marker\n");
        ToolResult result = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"marker\",\"exclude\":\"*.min.js\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("a.js"), result.content());
        assertFalse(result.content().contains("a.min.js"), result.content());
    }

    @Test
    void 正则搜索与非法正则处理() throws Exception {
        write("a.txt", "id=123\nid=abc\n");
        ToolResult ok = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"id=\\\\d+\",\"regex\":true}"));
        assertTrue(ok.ok(), ok.content());
        assertTrue(ok.content().contains("\\d+") || ok.content().contains("id=123"), ok.content());

        ToolResult bad = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"[unclosed\",\"regex\":true}"));
        assertFalse(bad.ok());
        assertTrue(bad.content().contains("正则"), bad.content());
    }

    @Test
    void 非正则模式下元字符按字面量处理() throws Exception {
        write("a.txt", "a.b\naxb\n");
        ToolResult result = searchTool.execute(ctx(tempDir), json("{\"keyword\":\"a.b\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("a.b"), result.content());
        // axb 不应命中（点号未被当作通配符）
        assertFalse(result.content().contains("axb"), result.content());
    }

    @Test
    void 通配符查找文件名() throws Exception {
        write("src/Main.java", "class Main {}\n");
        write("src/Util.java", "class Util {}\n");
        write("src/app.js", "x\n");
        ToolResult result = globTool.execute(ctx(tempDir), json("{\"pattern\":\"**/*.java\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("src/Main.java"), result.content());
        assertTrue(result.content().contains("src/Util.java"), result.content());
        assertFalse(result.content().contains("app.js"), result.content());
    }

    @Test
    void 通配符跳过噪音目录() throws Exception {
        write("node_modules/x.js", "x\n");
        write("keep.js", "x\n");
        ToolResult result = globTool.execute(ctx(tempDir), json("{\"pattern\":\"**/*.js\"}"));
        assertTrue(result.ok(), result.content());
        assertTrue(result.content().contains("keep.js"), result.content());
        assertFalse(result.content().contains("node_modules"), result.content());
    }

    @Test
    void glob与search都受工作区边界约束() throws Exception {
        assertFalse(searchTool.execute(ctx(null), json("{\"keyword\":\"x\"}")).ok());
        assertFalse(
                globTool.execute(ctx(null), json("{\"pattern\":\"*.java\"}")).ok());
        assertFalse(readTool.execute(ctx(null), json("{\"path\":\"a.txt\"}")).ok());
    }
}
