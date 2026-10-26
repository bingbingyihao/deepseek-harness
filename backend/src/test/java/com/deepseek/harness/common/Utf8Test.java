package com.deepseek.harness.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * UTF-8 字节截断测试。
 *
 * <p>这组用例守的是一个具体故障：MySQL 的 TEXT/MEDIUMTEXT 容量按<b>字节</b>算，中文在 utf8mb4 下占 3 字节。
 * 若按字符数判断长度，2 万汉字看着「才 2 万」，实际已 6 万字节，轻易越过 TEXT(64KB) 边界，
 * 触发 Data too long 让整条消息落库失败，进而打断工具调用循环。
 */
class Utf8Test {

    @Test
    void 按字节计算长度而非字符数() {
        assertEquals(6, Utf8.byteLength("你好")); // 2 个汉字 × 3 字节
        assertEquals(6, Utf8.byteLength("abcabc"));
        assertEquals(0, Utf8.byteLength(null));
        assertEquals(0, Utf8.byteLength(""));
        // 字符数相近、字节数差异巨大：正是按字符判断会误判的地方
        assertEquals("你好".length(), 2);
        assertEquals("你好".length() * 3, Utf8.byteLength("你好"));
    }

    @Test
    void 未超限时返回原串() {
        assertEquals("你好世界", Utf8.truncateBytes("你好世界", 100));
    }

    @Test
    void 超限时按字节截断且结果不超限() {
        String text = "你好世界你好世界"; // 24 字节
        String cut = Utf8.truncateBytes(text, 10);
        assertTrue(Utf8.byteLength(cut) <= 10, "截断后字节数必须 ≤ 上限");
        assertEquals("你好世", cut); // 3+3+3=9 字节，第 4 个汉字会到 12 字节故不含
    }

    /**
     * 截断必须落在字符边界：切出半个 UTF-8 字符会解码成替换符（乱码），
     * 那种内容写进文件和数据库都是脏数据。
     */
    @Test
    void 截断不产生半个字符() {
        String text = "a你b好c世"; // 1+3+1+3+1+3 = 12 字节
        for (int limit = 1; limit <= Utf8.byteLength(text); limit++) {
            String cut = Utf8.truncateBytes(text, limit);
            assertTrue(Utf8.byteLength(cut) <= limit, "limit=" + limit + " 时字节数超限：" + cut);
            // 能原样重新编码回等长字节，说明没有截断出非法序列
            assertEquals(Utf8.byteLength(cut), cut.getBytes(StandardCharsets.UTF_8).length);
            assertTrue(text.startsWith(cut), "截断结果必须是原文前缀");
        }
    }

    @Test
    void 上限为零或负数返回空串() {
        assertEquals("", Utf8.truncateBytes("你好", 0));
        assertEquals("", Utf8.truncateBytes("你好", -5));
    }

    @Test
    void null原样返回() {
        assertNull(Utf8.truncateBytes(null, 10));
    }

    /** 4 字节字符（如 emoji）同样不能被切坏。 */
    @Test
    void 处理四字节字符() {
        String emoji = "😀"; // 4 字节
        assertEquals(4, Utf8.byteLength(emoji));
        assertEquals("", Utf8.truncateBytes(emoji, 3), "只给 3 字节时不应切出半个 emoji");
        assertEquals(emoji, Utf8.truncateBytes(emoji, 4));
    }
}
