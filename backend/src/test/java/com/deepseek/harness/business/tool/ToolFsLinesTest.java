package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ToolFs 行处理与预览工具方法测试：行尾符探测、按行拆分/重建、带行号渲染、diff 预览。 */
class ToolFsLinesTest {

    @Test
    void 行尾符探测() {
        assertEquals("\r\n", ToolFs.dominantEol("a\r\nb\r\n"));
        assertEquals("\n", ToolFs.dominantEol("a\nb\n"));
        assertEquals("\r", ToolFs.dominantEol("a\rb\r"));
        // 无换行符时默认 LF
        assertEquals("\n", ToolFs.dominantEol("abc"));
        // 混合时以多数为准
        assertEquals("\r\n", ToolFs.dominantEol("a\r\nb\r\nc\n"));
    }

    @Test
    void 按行拆分不丢行() {
        assertEquals(List.of("a", "b"), ToolFs.splitLines("a\nb"));
        // 结尾换行符不应产生额外空行
        assertEquals(List.of("a", "b"), ToolFs.splitLines("a\nb\n"));
        assertEquals(List.of("a", "b"), ToolFs.splitLines("a\r\nb\r\n"));
        assertEquals(List.of("a", "b"), ToolFs.splitLines("a\rb\r"));
        assertEquals(List.of(), ToolFs.splitLines(""));
        assertEquals(List.of(""), ToolFs.splitLines("\n"));
        // 保留空行结构
        assertEquals(List.of("a", "", "b"), ToolFs.splitLines("a\n\nb"));
    }

    @Test
    void 尾部换行符探测() {
        assertTrue(ToolFs.endsWithEol("a\n"));
        assertTrue(ToolFs.endsWithEol("a\r\n"));
        assertFalse(ToolFs.endsWithEol("a"));
        assertFalse(ToolFs.endsWithEol(""));
    }

    @Test
    void 带行号渲染为1based且对齐() {
        String rendered = ToolFs.withLineNumbers(List.of("a", "b"), 9);
        assertEquals(" 9 | a\n10 | b", rendered);
        assertEquals("", ToolFs.withLineNumbers(List.of(), 1));
    }

    @Test
    void diff预览只显示变化段() {
        String before = "l1\nl2\nl3\nl4\nl5\n";
        String after = "l1\nl2\nX\nl4\nl5\n";
        String diff = ToolFs.previewDiff(before, after, "f.txt", 1, 100);
        assertTrue(diff.contains("- l3"), diff);
        assertTrue(diff.contains("+ X"), diff);
        // 未变化的行只作为上下文出现，不应带 +/- 前缀
        assertFalse(diff.contains("- l1"), diff);
        assertFalse(diff.contains("+ l5"), diff);
    }

    @Test
    void diff预览处理内容无变化与超长() {
        assertTrue(ToolFs.previewDiff("a\n", "a\n", "f", 1, 100).contains("内容无变化"));
        String many = ToolFs.previewDiff("a\nb\nc\n", "", "f", 0, 1);
        assertTrue(many.contains("差异过长"), many);
    }
}
