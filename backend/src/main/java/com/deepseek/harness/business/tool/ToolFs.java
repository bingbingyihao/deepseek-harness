package com.deepseek.harness.business.tool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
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

    /**
     * 文本文件的主换行符风格（供按行编辑/写入时保持原风格，避免整文件 diff 变红）。
     *
     * @return {@code "\r\n"} / {@code "\n"} / {@code "\r"}；无法判断时返回 {@code "\n"}
     */
    static String dominantEol(String text) {
        int crlf = 0;
        int lf = 0;
        int cr = 0;
        for (int i = 0; text != null && i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    crlf++;
                    i++;
                } else {
                    cr++;
                }
            } else if (c == '\n') {
                lf++;
            }
        }
        if (crlf >= lf && crlf >= cr) {
            return crlf > 0 ? "\r\n" : "\n";
        }
        return lf >= cr ? "\n" : "\r";
    }

    /**
     * 按行拆分文本，返回的每行都不含行尾符（\n / \r）。
     *
     * <p>语义：N 行文本 + 结尾换行符 → N 行；结尾无换行符时最后一行同样计入。
     */
    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        int start = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\r') {
                lines.add(text.substring(start, i));
                i += (i + 1 < text.length() && text.charAt(i + 1) == '\n') ? 2 : 1;
                start = i;
            } else if (c == '\n') {
                lines.add(text.substring(start, i));
                i++;
                start = i;
            } else {
                i++;
            }
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    /** 用给定 EOL 把行列表重建为文本（不自动补尾部换行符）。 */
    static String joinLines(List<String> lines, String eol) {
        return String.join(eol, lines);
    }

    /** 文本是否以换行符结尾（按行编辑后据此决定是否补回尾行尾符）。 */
    static boolean endsWithEol(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        char last = text.charAt(text.length() - 1);
        return last == '\n' || last == '\r';
    }

    /**
     * 原子写入文本：先写同目录临时文件，再 move 覆盖，避免写一半崩溃留下损坏文件。
     *
     * <p>临时文件以 {@code .dsh-} 开头（点文件，不会被 list_files 展示），失败路径会清理残留。
     */
    static void writeTextAtomic(Path file, String text) throws IOException {
        Path dir = file.getParent();
        if (dir == null) {
            throw new IOException("无法解析父目录: " + file);
        }
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".dsh-", ".tmp");
        try {
            Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                // 少数文件系统不支持原子 move：退化为普通覆盖（内容仍完整）
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 带行号渲染：1-based、行号右对齐，形如 {@code "  12 | 代码"}。 */
    static String withLineNumbers(List<String> lines, int startLine) {
        if (lines.isEmpty()) {
            return "";
        }
        int last = startLine + lines.size() - 1;
        int width = String.valueOf(last).length();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            String no = String.valueOf(startLine + i);
            sb.append(" ".repeat(Math.max(width - no.length(), 0)))
                    .append(no)
                    .append(" | ")
                    .append(lines.get(i));
            if (i < lines.size() - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 生成简版 unified diff 预览（供写类工具的审批预览使用）。
     *
     * <p>先掐掉公共的前缀与后缀行，只输出变化段及其前后 {@code context} 行上下文；
     * 目的是让用户「看清将改什么」，不追求 patch 可直接套用。
     */
    static String previewDiff(String oldText, String newText, String label, int context, int maxLines) {
        List<String> before = splitLines(oldText == null ? "" : oldText);
        List<String> after = splitLines(newText == null ? "" : newText);
        StringBuilder sb = new StringBuilder();
        sb.append("--- ").append(label).append("（当前 ").append(before.size()).append(" 行）\n");
        sb.append("+++ ").append(label).append("（变更后 ").append(after.size()).append(" 行）\n");

        int maxPrefix = Math.min(before.size(), after.size());
        int prefix = 0;
        while (prefix < maxPrefix && before.get(prefix).equals(after.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < maxPrefix - prefix
                && before.get(before.size() - 1 - suffix).equals(after.get(after.size() - 1 - suffix))) {
            suffix++;
        }
        int beforeEnd = before.size() - suffix;
        int afterEnd = after.size() - suffix;

        StringBuilder body = new StringBuilder();
        int emitted = 0;
        for (int i = Math.max(0, prefix - context); i < prefix && emitted < maxLines; i++, emitted++) {
            body.append("  ").append(before.get(i)).append('\n');
        }
        for (int i = prefix; i < beforeEnd && emitted < maxLines; i++, emitted++) {
            body.append("- ").append(before.get(i)).append('\n');
        }
        for (int i = prefix; i < afterEnd && emitted < maxLines; i++, emitted++) {
            body.append("+ ").append(after.get(i)).append('\n');
        }
        for (int i = beforeEnd;
                i < Math.min(before.size(), beforeEnd + context) && emitted < maxLines;
                i++, emitted++) {
            body.append("  ").append(before.get(i)).append('\n');
        }
        sb.append(body);
        if (emitted >= maxLines) {
            sb.append("…（差异过长，仅显示前 ").append(maxLines).append(" 行）\n");
        }
        if (before.equals(after)) {
            sb.append("（内容无变化）\n");
        }
        return sb.toString();
    }

    /** 相对工作区根目录的展示路径（统一正斜杠）。 */
    static String displayPath(Path root, Path file) {
        try {
            return root.relativize(file).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return file.toString().replace('\\', '/');
        }
    }

    static boolean isNoiseDir(Path dir) {
        return NOISE_DIRS.contains(dir.getFileName().toString());
    }

    /**
     * 相对路径中是否存在噪音目录段（.git / node_modules / target 等）。
     *
     * <p><b>必须按段名判断</b>：早期实现写成 {@code base.resolve(part)} 且未累积路径，
     * 相当于始终只判断 {@code base/第一段之中的某一段}——对 {@code a/b/node_modules/x} 判定的是
     * {@code base/node_modules} 而非 {@code base/a/b/node_modules}，导致深层依赖目录不被跳过；
     * 反过来若工作区根下恰好存在 {@code node_modules}，则任何含该名字路径段的文件都会被误跳过。
     *
     * @param relPath 相对工作区根（或所给 base）的路径
     */
    static boolean underNoiseDir(Path relPath) {
        for (Path part : relPath) {
            if (isNoiseDir(part)) {
                return true;
            }
        }
        return false;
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
