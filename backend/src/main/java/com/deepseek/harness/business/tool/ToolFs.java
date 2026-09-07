package com.deepseek.harness.business.tool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** 文件类工具的通用辅助。 */
final class ToolFs {

    private static final Set<String> NOISE_DIRS =
            Set.of(".git", ".idea", ".svn", "node_modules", "target", "dist", "build", ".venv", "venv", "__pycache__");

    private static final Set<String> BINARY_EXTS =
            Set.of("png", "jpg", "jpeg", "gif", "webp", "ico", "pdf", "zip", "gz", "jar", "class", "exe", "dll", "so");

    /** 二进制探测字节数：仅扫描文件头部即可判断是否为二进制。 */
    private static final int BINARY_PROBE_BYTES = 8000;

    private ToolFs() {}

    static boolean isNoiseDir(Path dir) {
        return NOISE_DIRS.contains(dir.getFileName().toString());
    }

    static boolean isProbablyText(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        return dot < 0 || !BINARY_EXTS.contains(name.substring(dot + 1));
    }

    /**
     * 读取文本文件，超过 maxBytes 时抛异常；返回内容（已按 UTF-8）。
     *
     * <p>与 FileService 一致的安全性：文件头含 NUL 字节（典型二进制特征）或非 UTF-8
     * 严格解码失败时直接拒绝，避免把二进制内容按文本读入后（以替换符呈现）再误写回导致损坏。
     */
    static String readText(Path file, long maxBytes) throws IOException {
        if (!Files.exists(file)) {
            throw new IOException("文件不存在: " + file);
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("不是普通文件: " + file);
        }
        long size = Files.size(file);
        if (size > maxBytes) {
            throw new IOException("文件过大（" + size + " 字节），超过 " + maxBytes + " 字节限制");
        }
        byte[] raw = Files.readAllBytes(file);
        int probe = Math.min(raw.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < probe; i++) {
            if (raw[i] == 0) {
                throw new IOException("疑似二进制文件，已拒绝按文本读取: " + file);
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IOException("文件非 UTF-8 编码，已拒绝按文本读取（可能为二进制）: " + file);
        }
    }
}
