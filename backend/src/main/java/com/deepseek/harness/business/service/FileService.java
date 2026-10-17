package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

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

    /** 服务端安全配置（用于 root 范围约束，见 harness.file-roots）。 */
    private final HarnessProperties props;

    /** 允许在线编辑的单个文件大小上限。 */
    private static final long MAX_EDIT_BYTES = 512L * 1024;

    /** 允许在线保存的单个文件大小上限（防止大内容一次写满磁盘）。 */
    private static final long MAX_SAVE_BYTES = 1024L * 1024;

    /** 允许图片预览的文件扩展名白名单（小写、不含点）。 */
    private static final Set<String> IMAGE_EXTS = Set.of("png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "avif");

    /** 图片预览的单个文件大小上限。 */
    private static final long MAX_PREVIEW_BYTES = 20L * 1024 * 1024;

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

    /**
     * 返回可安全预览的图片文件路径（白名单扩展名 + 大小上限），由 Controller 直接输出原始字节流。
     *
     * <p>仅用于只读预览：不经过文本解码，也不提供任何写入入口。
     */
    public Path resolvePreviewableImage(String root, String path) {
        Path base = requireDirectory(root);
        Path file = resolveUnder(base, path);
        if (!Files.isRegularFile(file)) {
            throw new BizException(400, "文件不存在或不可访问: " + file);
        }
        String ext = extensionOf(file.getFileName().toString());
        if (!IMAGE_EXTS.contains(ext)) {
            throw new BizException(400, "仅支持预览图片文件（png/jpg/jpeg/gif/webp/bmp/ico/avif）");
        }
        try {
            long size = Files.size(file);
            if (size > MAX_PREVIEW_BYTES) {
                throw new BizException(400, "图片过大（" + size + " 字节），预览仅支持 ≤ 20MB 的文件");
            }
        } catch (IOException e) {
            throw new BizException(500, "读取文件失败: " + e.getMessage());
        }
        return file;
    }

    /**
     * 解析「只读批量导出」的源目录：root 内的某个目录（dir 缺省即 root 本身）。
     *
     * <p>复用与读写接口完全相同的边界校验（root 白名单 + 越界拒绝 + 符号链接逃逸防护），
     * 避免导出接口成为比编辑器更宽松的旁路；这里只做路径解析与存在性校验，不读取任何内容。
     */
    public Path resolveExportSource(String root, String dir) {
        Path base = requireDirectory(root);
        Path target = resolveUnder(base, blankToRoot(base, dir));
        if (!Files.isDirectory(target)) {
            throw new BizException(400, "目录不存在或不可访问: " + target);
        }
        return target;
    }

    /** 保存文本文件（UTF-8 覆盖写入）；父目录不存在时在根目录内自动创建。 */
    public Map<String, Object> save(String root, String path, String content) {
        if (content == null) {
            throw new BizException(400, "文件内容不能为空");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_SAVE_BYTES) {
            throw new BizException(400, "保存内容过大（" + bytes.length + " 字节），单次保存仅支持 ≤ " + MAX_SAVE_BYTES + " 字节，请分块写入");
        }
        Path base = requireDirectory(root);
        Path file = resolveUnder(base, path);
        if (Files.exists(file) && Files.isDirectory(file)) {
            throw new BizException(400, "目标路径是目录，不能保存文件内容");
        }
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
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

    /**
     * 上传文件到工作区根目录内（支持单文件 / 多文件 / 目录批量）。
     *
     * <p>目录上传由前端展开为「多个文件 + 各自相对路径（含目录层级）」。
     * overwrite=false 时若目标文件/目录已存在则整体拒绝（返回冲突列表，由前端确认后重传）；
     * overwrite=true 时文件覆盖写入，但「文件与目录同名冲突」始终拒绝。
     */
    public Map<String, Object> upload(
            String root, MultipartFile[] files, List<String> relativePaths, boolean overwrite) {
        Path base = requireDirectory(root);
        if (files == null || files.length == 0) {
            throw new BizException(400, "未选择要上传的文件");
        }

        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> saved = new ArrayList<>();
        Set<Path> targets = new LinkedHashSet<>();

        for (int i = 0; i < files.length; i++) {
            MultipartFile file = files[i];
            if (file == null || file.isEmpty()) {
                continue;
            }
            String relative = relativePath(file, relativePaths, i);
            Path target = resolveUnder(base, relative);
            if (!targets.add(target)) {
                continue; // 同一路径重复选择时仅上传一次
            }
            if (Files.isDirectory(target)) {
                conflicts.add(conflictEntry(relative, "同名目录已存在"));
                continue;
            }
            if (Files.exists(target) && !overwrite) {
                conflicts.add(conflictEntry(relative, "同名文件已存在"));
            }
        }

        if (!conflicts.isEmpty()) {
            String names =
                    conflicts.stream().map(c -> String.valueOf(c.get("path"))).collect(Collectors.joining("、"));
            throw new BizException(409, "以下文件/目录已存在，是否覆盖？：" + names);
        }

        for (int i = 0; i < files.length; i++) {
            MultipartFile file = files[i];
            if (file == null || file.isEmpty()) {
                continue;
            }
            String relative = relativePath(file, relativePaths, i);
            Path target = resolveUnder(base, relative);
            if (!targets.contains(target)) {
                continue;
            }
            targets.remove(target);
            try {
                Files.createDirectories(target.getParent());
                try (InputStream in = file.getInputStream()) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", relative);
                entry.put("size", Files.size(target));
                saved.add(entry);
            } catch (IOException e) {
                throw new BizException(500, "保存文件失败: " + relative + " - " + e.getMessage());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", base.toString());
        result.put("count", saved.size());
        result.put("saved", saved);
        return result;
    }

    /** 附件相对路径：目录上传时前端随附相对路径数组，单文件上传时退化为文件名。 */
    private String relativePath(MultipartFile file, List<String> relativePaths, int index) {
        if (relativePaths != null && index < relativePaths.size()) {
            String relative = relativePaths.get(index);
            if (relative != null && !relative.isBlank()) {
                return relative.trim();
            }
        }
        String name = file.getOriginalFilename();
        return (name == null || name.isBlank()) ? "upload-" + index : name;
    }

    private Map<String, Object> conflictEntry(String path, String reason) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", path);
        entry.put("reason", reason);
        return entry;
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
        ensureRootAllowed(base);
        return base;
    }

    /**
     * root 是否落在服务端允许的目录范围内（{@code harness.file-roots}）。
     *
     * <p>root 完全由客户端指定：默认（未配置白名单）下即为「进程权限内的任意目录」，
     * 这是「用户主动打开任意本地文件夹编辑」的既定产品行为，边界由本地访问控制链承担。
     * 配置 {@code harness.file-roots} 后收敛为「只能是这些目录及其子目录」，
     * 比较前先解析真实路径，避免用指向白名单内的符号链接绕到外部。
     */
    private void ensureRootAllowed(Path base) {
        List<String> allowed = props.getFileRoots();
        if (allowed == null || allowed.isEmpty()) {
            return;
        }
        Path baseReal;
        try {
            baseReal = base.toRealPath();
        } catch (IOException e) {
            throw new BizException(400, "根目录解析失败（可能存在符号链接循环）: " + base);
        }
        for (String raw : allowed) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Path allowedReal;
            try {
                allowedReal = Path.of(raw.trim()).toAbsolutePath().normalize().toRealPath();
            } catch (IOException e) {
                log.warn("harness.file-roots 中的目录不可用，已跳过: {}", raw);
                continue;
            }
            if (baseReal.equals(allowedReal) || baseReal.startsWith(allowedReal)) {
                return;
            }
        }
        throw new BizException(400, "该目录不在服务端允许的编辑范围内: " + base);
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
        ensureNoSymlinkEscape(base, target, raw);
        return target;
    }

    /** 符号链接逃逸防护：目标或其最近存在的祖先若经符号链接解析到 base 真实目录之外则拒绝。 */
    private void ensureNoSymlinkEscape(Path base, Path target, String raw) {
        try {
            Path baseReal = base.toRealPath();
            Path probe = target;
            while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
            }
            if (probe == null) {
                return;
            }
            Path probeReal = probe.toRealPath();
            if (!probeReal.startsWith(baseReal)) {
                throw new BizException(400, "路径经符号链接指向允许范围之外: " + raw);
            }
        } catch (IOException e) {
            throw new BizException(400, "路径解析失败（可能存在符号链接循环）: " + raw);
        }
    }

    private String blankToRoot(Path base, String dir) {
        return dir == null || dir.isBlank() ? base.toString() : dir;
    }

    /** 取文件名的小写扩展名（不含点；无扩展名返回空串）。 */
    private String extensionOf(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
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
