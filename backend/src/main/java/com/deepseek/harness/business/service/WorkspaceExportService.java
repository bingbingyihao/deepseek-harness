package com.deepseek.harness.business.service;

import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

/**
 * 工作区导出服务：把工作区目录打包成 ZIP 供浏览器下载。
 *
 * <p>定位是「用户把自己的工作成果带走」的只读出口，因此：
 *
 * <ul>
 *   <li><b>只读</b>：只读取文件写入压缩流，绝不在工作区里新建/改写/删除任何东西；
 *   <li><b>边界一致</b>：源目录由 {@link FileService#resolveExportSource} 解析，与文件编辑器
 *       共用同一套 root 白名单、越界拒绝与符号链接逃逸校验，不构成更宽松的旁路；
 *   <li><b>可预期</b>：先扫描统计再开始写包，超限（文件数/总体积）直接以明确错误拒绝，
 *       而不是吐一个半截的坏包；边遍历边写，不在内存里攒整包、不落临时文件；
 *   <li><b>不逃逸</b>：不跟随符号链接（可能指向工作区之外），压缩包内的条目名也会清洗，
 *       避免用户在本地解压时被 {@code ../} 写到目标目录之外（Zip Slip）。
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceExportService {

    /** 默认排除的目录名（构建产物 / 依赖 / 版本库），按小写比较。 */
    private static final Set<String> NOISE_DIRS = Set.of(
            ".git",
            ".svn",
            ".hg",
            ".idea",
            ".vscode",
            ".vs",
            "node_modules",
            "target",
            "dist",
            "build",
            "out",
            "__pycache__",
            ".venv",
            "venv",
            ".next",
            ".nuxt",
            ".gradle",
            "coverage",
            ".pytest_cache");

    /** 单包文件数上限：条目过多时下载本身已失去意义，不如让用户缩小范围。 */
    private static final int MAX_FILES = 20000;

    /** 单包未压缩总体积上限（1GB）：按此量级估算响应流量与浏览器侧资源占用。 */
    private static final long MAX_TOTAL_BYTES = 1024L * 1024 * 1024;

    /** 文件编辑器文件服务：仅为复用其 root 边界校验（白名单 + 越界 + 符号链接）。 */
    private final FileService fileService;

    /**
     * 扫描导出范围（不读取文件内容），供 Controller 提前给出大小/数量并在超限时报错。
     *
     * @param root 工作区根目录（绝对路径）
     * @param dir 要导出的子目录（相对或绝对，缺省为 root 本身）
     * @param excludeNoise 是否排除构建产物/依赖/版本库目录
     */
    public ExportPlan plan(String root, String dir, boolean excludeNoise) {
        Path source = fileService.resolveExportSource(root, dir);
        Scan scan = scan(source, excludeNoise);
        List<Path> files = scan.files();
        long bytes = 0;
        for (Path file : files) {
            try {
                bytes += Files.size(file);
            } catch (IOException ignored) {
                // 扫描期间文件消失/不可读：不计入体积，真正写入时再按情况跳过
            }
        }
        if (files.size() > MAX_FILES) {
            throw new BizException(400, "目录内文件过多（超过 " + MAX_FILES + " 个），请选择更小的子目录后再导出");
        }
        if (bytes > MAX_TOTAL_BYTES) {
            throw new BizException(
                    400,
                    "目录体积过大（约 " + (bytes / 1024 / 1024) + " MB，上限 " + (MAX_TOTAL_BYTES / 1024 / 1024)
                            + " MB），请选择更小的子目录后再导出");
        }
        return new ExportPlan(source, archiveRootName(source), files, scan.directories(), bytes);
    }

    /**
     * 把计划中的文件打包写入 out。
     *
     * <p>本方法<b>不关闭</b> out，但会 finish 压缩流以保证 ZIP 中央目录完整；调用方负责
     * 关闭输出流，并在异常时中断连接，避免把坏包当成正常下载交给用户。
     */
    public ExportSummary write(ExportPlan plan, OutputStream out) {
        Path source = plan.source();
        String archiveRoot = plan.archiveRoot();
        ZipOutputStream zip = new ZipOutputStream(out);
        zip.setLevel(Deflater.BEST_SPEED); // 导出追求「尽快拿到结果」，压缩率是次要目标
        ExportSummary summary = new ExportSummary(archiveRoot);
        try {
            // 目录条目先写：即使某目录下全是不可读文件，解压后也能看到目录结构
            for (Path dir : plan.directories()) {
                addDirectory(
                        zip, archiveRoot + "/" + posix(source.relativize(dir).toString()));
                summary.directories++;
            }
            addDirectory(zip, archiveRoot + "/");

            for (Path file : plan.files()) {
                String entryName =
                        archiveRoot + "/" + posix(source.relativize(file).toString());
                try {
                    long size = Files.size(file);
                    zip.putNextEntry(new ZipEntry(entryName));
                    try (var in = Files.newInputStream(file)) {
                        StreamUtils.copy(in, zip);
                    }
                    zip.closeEntry();
                    summary.files++;
                    summary.bytes += size;
                } catch (IOException e) {
                    // 单个文件读不动（被占用/权限/恰好被删除）只跳过它，不毁掉整包：
                    // 工作区里被 IDE 或后台进程占用的文件很常见，整包失败对用户毫无价值。
                    log.debug("导出时跳过不可读文件: {}（{}）", file, e.getMessage());
                    summary.skipped.add(new Skipped(entryName, friendlyReason(e)));
                    closeQuietly(zip);
                }
            }
            zip.finish();
        } catch (IOException e) {
            throw new BizException(500, "打包导出失败: " + e.getMessage());
        }
        log.info(
                "工作区导出：源={}，文件 {} 个，目录 {} 个，{} 字节，跳过 {} 个",
                source,
                summary.files,
                summary.directories,
                summary.bytes,
                summary.skipped.size());
        return summary;
    }

    /**
     * 遍历源目录收集待导出文件（按路径排序，保证同一目录每次导出顺序稳定）。
     *
     * <p>显式跳过符号链接：链接可能指向工作区之外，跟随它就会把边界外的内容打进包里，
     * 与文件编辑器「符号链接不得逃逸」的约束相冲突。
     */
    private Scan scan(Path source, boolean excludeNoise) {
        List<Path> files = new ArrayList<>();
        List<Path> dirs = new ArrayList<>();
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(source)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (Files.isSymbolicLink(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (excludeNoise
                            && NOISE_DIRS.contains(dir.getFileName().toString().toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    // 目录本身也记录下来：空目录不会出现在任何文件路径里，只能在此收集
                    dirs.add(dir);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (files.size() > MAX_FILES) {
                        return FileVisitResult.TERMINATE; // 多收一个即可判定超限，交由 plan 报错
                    }
                    files.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 单个条目不可访问（权限/占用）：跳过，其余照常导出
                    log.debug("扫描导出范围时跳过不可访问的条目: {}（{}）", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new BizException(500, "读取目录失败: " + e.getMessage());
        }
        files.sort(Comparator.comparing(Path::toString));
        dirs.sort(Comparator.comparing(Path::toString)); // 父目录排在前，条目顺序稳定
        return new Scan(files, dirs);
    }

    /** 一次目录扫描的结果：待打包文件 + 待创建目录（含空目录）。 */
    private record Scan(List<Path> files, List<Path> directories) {}

    /** 压缩包内的顶层目录名：取源目录名，清洗后为空则兜底 workspace。 */
    private String archiveRootName(Path source) {
        Path fileName = source.getFileName();
        String name = sanitizeEntryName(fileName == null ? "" : fileName.toString());
        return name.isEmpty() ? "workspace" : name;
    }

    /**
     * 清洗压缩包内条目名：只取最后一段名字，并去掉控制字符与开头的点。
     *
     * <p>压缩包是交给用户在自己机器上解压的，条目名里若含 {@code ../} 或绝对路径，
     * 部分解压工具会写到目标目录之外（Zip Slip）。这里从生成侧直接掐断该可能：
     * 先丢弃路径部分（{@code ../../etc/passwd} → {@code passwd}），再清洗非法字符。
     */
    public static String sanitizeEntryName(String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            sb.append(c < 0x20 || c == 0x7f ? '_' : c);
        }
        String cleaned = sb.toString().trim();
        while (cleaned.startsWith(".")) { // "." / ".." 开头的点统一剥掉，避免出界或隐藏名
            cleaned = cleaned.substring(1);
        }
        return cleaned.trim();
    }

    private String friendlyReason(IOException e) {
        return e instanceof AccessDeniedException ? "无读取权限（可能被其他程序占用）" : "读取失败";
    }

    /** 结束当前条目：失败时压缩流可能处于「条目已开未关」状态，不关掉会污染后续条目。 */
    private void closeQuietly(ZipOutputStream zip) {
        try {
            zip.closeEntry();
        } catch (IOException ignored) {
            // 从未打开或已关闭，忽略
        }
    }

    private String posix(String value) {
        return value.replace('\\', '/');
    }

    private void addDirectory(ZipOutputStream zip, String entryName) throws IOException {
        zip.putNextEntry(new ZipEntry(entryName.endsWith("/") ? entryName : entryName + "/"));
        zip.closeEntry();
    }

    /**
     * 导出计划：写包前即可确定的源目录、包名、文件清单、目录清单与体积。
     *
     * <p>{@code directories} 来自扫描而非由文件路径反推——反推会漏掉**空目录**，
     * 用户解压后就看不到原目录结构。
     */
    public record ExportPlan(
            Path source, String archiveRoot, List<Path> files, List<Path> directories, long totalBytes) {}

    /** 导出结果统计（写包完成后可确定）。 */
    public static class ExportSummary {

        private final String archiveRoot;
        private final List<Skipped> skipped = new ArrayList<>();
        private int files;
        private int directories;
        private long bytes;

        ExportSummary(String archiveRoot) {
            this.archiveRoot = archiveRoot;
        }

        public String getArchiveRoot() {
            return archiveRoot;
        }

        public int getFiles() {
            return files;
        }

        public int getDirectories() {
            return directories;
        }

        public long getBytes() {
            return bytes;
        }

        public List<Skipped> getSkipped() {
            return skipped;
        }
    }

    /** 被跳过的条目（单个文件不可读时不影响整包，只在此记录）。 */
    public record Skipped(String path, String reason) {}
}
