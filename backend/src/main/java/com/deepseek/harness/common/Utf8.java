package com.deepseek.harness.common;

import java.nio.charset.StandardCharsets;

/**
 * UTF-8 文本的字节级工具。
 *
 * <p>之所以需要「按字节」而不是「按字符」判断长度：MySQL 的 TEXT / MEDIUMTEXT 容量以<b>字节</b>计，
 * 而中文字符在 utf8mb4 下占 3~4 字节。按 {@code String.length()}（UTF-16 码元数）判断会严重低估，
 * 典型的「看着只有 2 万字符、实际 6 万字节」越过 TEXT(64KB) 边界，正是落库失败后整轮对话被中断的成因。
 *
 * <p>截断必须落在字符边界上：UTF-8 的续字节形如 {@code 10xxxxxx}，若直接按偏移切开会切出半个字符，
 * 该字节序列再解码即变成替换符（乱码）。{@link #truncateBytes} 会先回退到非续字节处再切。
 */
public final class Utf8 {

    private Utf8() {}

    /** 文本的 UTF-8 字节数（null 视为 0）。 */
    public static int byteLength(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * 按 UTF-8 字节上限截断文本，绝不切断多字节字符。
     *
     * @param text     原文；null 时原样返回 null
     * @param maxBytes 字节上限（&le; 0 时返回空串）
     * @return 字节数不超过 maxBytes 的文本前缀
     */
    public static String truncateBytes(String text, int maxBytes) {
        if (text == null) {
            return null;
        }
        if (maxBytes <= 0) {
            return "";
        }
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length <= maxBytes) {
            return text;
        }
        // maxBytes < raw.length，故 raw[maxBytes] 必定可访问
        int end = maxBytes;
        while (end > 0 && (raw[end] & 0xC0) == 0x80) {
            end--; // 回退越过的续字节，保证只截在字符首字节之后
        }
        return new String(raw, 0, end, StandardCharsets.UTF_8);
    }
}
