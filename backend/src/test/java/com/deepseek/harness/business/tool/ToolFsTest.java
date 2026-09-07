package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 工具文本读取安全测试：超大文件 / 二进制 NUL / 非法 UTF-8 必须被拒绝。 */
class ToolFsTest {

    @TempDir
    Path tempDir;

    @Test
    void 正常UTF8文本可读() throws Exception {
        Path file = tempDir.resolve("a.txt");
        Files.writeString(file, "hello 中文\n", StandardCharsets.UTF_8);
        assertEquals("hello 中文\n", ToolFs.readText(file, 1024));
    }

    @Test
    void 超过上限的文件被拒绝() throws Exception {
        Path file = tempDir.resolve("big.txt");
        Files.write(file, new byte[2048]);
        IOException e = assertThrows(IOException.class, () -> ToolFs.readText(file, 1024));
        assertTrue(e.getMessage().contains("过大"));
    }

    @Test
    void 含NUL的二进制被拒绝() throws Exception {
        Path file = tempDir.resolve("bin.dat");
        byte[] raw = new byte[64];
        raw[10] = 0;
        Files.write(file, raw);
        IOException e = assertThrows(IOException.class, () -> ToolFs.readText(file, 1024 * 1024));
        assertTrue(e.getMessage().contains("二进制"));
    }

    @Test
    void 非法UTF8被拒绝() throws Exception {
        Path file = tempDir.resolve("bad.txt");
        Files.write(file, new byte[] {(byte) 0xff, (byte) 0xfe, (byte) 0x41});
        IOException e = assertThrows(IOException.class, () -> ToolFs.readText(file, 1024 * 1024));
        assertTrue(e.getMessage().contains("UTF-8") || e.getMessage().contains("编码"));
    }

    @Test
    void 不存在的文件被拒绝() {
        IOException e = assertThrows(IOException.class, () -> ToolFs.readText(tempDir.resolve("nope.txt"), 1024));
        assertTrue(e.getMessage().contains("不存在"));
    }
}
