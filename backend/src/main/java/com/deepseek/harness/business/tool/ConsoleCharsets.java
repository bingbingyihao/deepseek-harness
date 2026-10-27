package com.deepseek.harness.business.tool;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Windows 控制台/子进程输出编码兜底。
 *
 * <p>中文 Windows 上 cmd 内置命令与部分命令行工具（如旧 JDK 下的 Maven）输出的是 GBK（CP936），
 * 直接按 UTF-8 解码会变成乱码再入库。统一策略：先按严格 UTF-8 解码；解码失败（非合法 UTF-8）时
 * 在 Windows 上回退为 GBK 转码，保证落到数据库/回传给模型的内容始终是 UTF-8 语义的字符串。
 */
public final class ConsoleCharsets {

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    private static final Charset GBK = gbkOrNull();

    private ConsoleCharsets() {}

    /** 将子进程输出的原始字节解码为字符串：UTF-8 优先，Windows 上 GBK 兜底。 */
    public static String decode(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            if (WINDOWS && GBK != null) {
                // 严格 UTF-8 失败：控制台多为 GBK，按 GBK 转码
                return GBK.decode(ByteBuffer.wrap(raw)).toString();
            }
            // 极端兜底：Latin-1 不会丢弃任何字节，避免替换字符
            return StandardCharsets.ISO_8859_1.decode(ByteBuffer.wrap(raw)).toString();
        }
    }

    private static Charset gbkOrNull() {
        try {
            return Charset.forName("GBK");
        } catch (Exception e) {
            return null;
        }
    }
}
