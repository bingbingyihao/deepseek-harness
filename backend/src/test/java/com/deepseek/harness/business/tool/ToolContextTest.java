package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 工具路径边界测试：越界("../"、绝对路径)与未绑定工作区都必须被拒绝。 */
class ToolContextTest {

    @TempDir
    Path tempDir;

    private ToolContext ctx(Path root) {
        return new ToolContext(root, 1L, null);
    }

    @Test
    void 工作区内相对路径正常解析() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("ws"));
        Files.createDirectories(root.resolve("src/main"));
        Path resolved = ctx(root).resolve("src/main");
        assertEquals(root.resolve("src/main").normalize(), resolved);
    }

    @Test
    void 点杠与点杠杠跳转被拒绝() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("ws"));
        ToolContext ctx = ctx(root);
        assertThrows(IllegalArgumentException.class, () -> ctx.resolve("../outside"));
        assertThrows(IllegalArgumentException.class, () -> ctx.resolve("a/../../outside"));
        assertThrows(IllegalArgumentException.class, () -> ctx.resolve(".."));
    }

    @Test
    void 指向工作区之外的绝对路径被拒绝() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("ws"));
        Path outside = Files.createDirectories(tempDir.resolve("other"));
        ToolContext ctx = ctx(root);
        assertThrows(IllegalArgumentException.class, () -> ctx.resolve(outside.toString()));
    }

    @Test
    void 未绑定工作区时拒绝一切操作() {
        ToolContext ctx = ctx(null);
        assertThrows(IllegalStateException.class, () -> ctx.resolve("."));
        assertThrows(IllegalStateException.class, () -> ctx.resolve("src/Main.java"));
    }
}
