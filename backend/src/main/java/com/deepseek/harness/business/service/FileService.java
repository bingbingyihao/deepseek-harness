package com.deepseek.harness.business.service;

import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 文件编辑器专用服务：目录树浏览、读取与保存文本文件。
 *
 * <p>与 AI 工具（read_file/edit_file）不同，此处面向「用户直接编辑」场景：
 * 所有操作都限定在调用方指定的根目录（root）之内，越界访问一律拒绝；
 * 文件按 UTF-8 严格解码，二进制文件与超大文件不允许在线编辑，避免误改损坏。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FileService {

    /** 允许在线编辑的单个文件大小上限。 */
    private static final long MAX_EDIT_BYTES = 512L * 1024;

    /** 二进制探测字节数：仅扫描文件头部即可判断是否为二进制。 */
    private static final int BINARY_PROBE_BYTES = 8000;

    /** 目录浏览：返回 dir（缺省为 root）的直接子项（目录在前、均按名称排序）。 */
    public Map<String, Object> list(String root, String dir) {
        Path base = requireDirectory(root);
        Path target = resolveUnder(base, blankToRoot(base, dir));
        if (!Files.isDirectory(target)) {
            throw new BizException(400, "目录不存在或不可访问: " + target);
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(target)) {
            stream.forEach(p -> {
                try {
                    boolean isDir = Files.isDirectory(p);
                    boolean isFile = Files.isRegularFile(p);
                    if (!isDir && !isFile) {
                        return; // 跳过符号链接等特殊项
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", p.getFileName().toString());
                    entry.put("path", p.toString());
                    entry.put("dir", isDir);
                    entry.put("size", isFile ? Files.size(p) : 0);
                    entries.add(entry);
                } catch (IOException ignored) {
                    // 单个条目读取失败不影响其余条目
                }
            });
        } catch (IOException e) {
            throw new BizException(500, "读取目录失败: " + e.getMessage());
        }

        entries.sort(Comparator.comparing((Map<String, Object> m) -> !(Boolean) m.get("dir"))
                .thenComparing(m -> String.valueOf(m.get("name")).toLowerCase(Locale.ROOT)));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", base.toString());
        result.put("dir", target.toString());
        result.put("entries", entries);
        return result;
    }

    /** 读取文本文件内容；二进制 / 非 UTF-8 / 超限文件抛出业务异常。 */
    public Map<String, Object> read(String root, String path) {
        Path base = requireDirectory(root);
        Path file = resolveUnder(base, path);
        if (!Files.isRegularFile(file)) {
            throw new BizException(400, "文件不存在或不可访问: " + file);
        }
        try {
            long size = Files.size(file);
            if (size > MAX_EDIT_BYTES) {
                throw new BizException(400, "文件过大（" + size + " 字节），在线编辑仅支持 ≤ " + MAX_EDIT_BYTES + " 字节的文本文件");
            }
            byte[] raw = Files.readAllBytes(file);
            if (containsNul(raw)) {
                throw new BizException(400, "该文件为二进制文件，暂不支持在线编辑: " + file.getFileName());
            }
            String content = utf8Strict(raw);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("root", base.toString());
            result.put("path", file.toString());
            result.put("name", file.getFileName().toString());
            result.put("size", size);
            result.put("content", content);
            return result;
        } catch (IOException e) {
            throw new BizException(500, "读取文件失败: " + e.getMessage());
        }
    }

    /** 保存文本文件（UTF-8 覆盖写入）；父目录不存在时在根目录内自动创建。 */
    public Map<String, Object> save(String root, String path, String content) {
        if (content == null) {
            throw new BizException(400, "文件内容不能为空");
        }
        Path base = requireDirectory(root);
        Path file = resolveUnder(base, path);
        if (Files.exists(file) && Files.isDirectory(file)) {
            throw new BizException(400, "目标路径是目录，不能保存文件内容");
        }
        try {
            Files.createDirectories(file.getParent());
            Files.write(
                    file,
                    content.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new BizException(500, "保存文件失败: " + e.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", base.toString());
        result.put("path", file.toString());
        result.put("name", file.getFileName().toString());
        try {
            result.put("size", Files.size(file));
        } catch (IOException ignored) {
            result.put("size", 0);
        }
        return result;
    }

    /** 校验根目录存在且为目录，返回规范化绝对路径。 */
    private Path requireDirectory(String root) {
        if (root == null || root.isBlank()) {
            throw new BizException(400, "缺少根目录参数");
        }
        Path base;
        try {
            base = Path.of(root.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BizException(400, "无效的根目录路径: " + root);
        }
        if (!Files.isDirectory(base)) {
            throw new BizException(400, "根目录不存在或不可访问: " + base);
        }
        return base;
    }

    /**
     * 把请求的相对/绝对路径安全解析到根目录内；解析后越界时拒绝。
     *
     * <p>dir/path 均支持根目录相对路径（如 src/main/java）与绝对路径两种写法，
     * 归一化后必须仍位于根目录内，杜绝 "../" 跳出工作区。
     */
    private Path resolveUnder(Path base, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(400, "缺少目标路径");
        }
        Path target;
        try {
            Path p = Path.of(raw.trim());
            target = p.isAbsolute() ? p.normalize() : base.resolve(p).normalize();
        } catch (Exception e) {
            throw new BizException(400, "无效的目标路径: " + raw);
        }
        if (!target.startsWith(base)) {
            throw new BizException(400, "路径超出允许范围: " + raw);
        }
        return target;
    }

    private String blankToRoot(Path base, String dir) {
        return dir == null || dir.isBlank() ? base.toString() : dir;
    }

    /** 探测文件头部是否含 NUL 字节（常见二进制特征）。 */
    private boolean containsNul(byte[] raw) {
        int probe = Math.min(raw.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < probe; i++) {
            if (raw[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /** 严格按 UTF-8 解码；编码非法时抛出，避免乱码后再写回造成损坏。 */
    private String utf8Strict(byte[] raw) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new BizException(400, "文件非 UTF-8 编码，暂不支持在线编辑（保存会破坏原编码）");
        }
    }
}
