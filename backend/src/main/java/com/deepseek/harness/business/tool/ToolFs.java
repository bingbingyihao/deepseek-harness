package com.deepseek.harness.business.tool;

import java.io.IOException;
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

    private ToolFs() {}

    static boolean isNoiseDir(Path dir) {
        return NOISE_DIRS.contains(dir.getFileName().toString());
    }

    static boolean isProbablyText(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        int dot = name.lastIndexOf('.');
        return dot < 0 || !BINARY_EXTS.contains(name.substring(dot + 1));
    }

    /** 读取文本文件，超过 maxBytes 时抛异常；返回内容（已按 UTF-8）。 */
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
        return Files.readString(file, StandardCharsets.UTF_8);
    }
}
