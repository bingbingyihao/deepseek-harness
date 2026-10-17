package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 工作区导出（ZIP）测试。
 *
 * <p>导出是「把工作区内容交给浏览器下载」的只读出口，因此这里固定三件最要紧的语义：
 *
 * <ul>
 *   <li>内容正确：目录结构与文件字节与源目录一致（含中文/二进制/空目录）；
 *   <li>边界与编辑器一致：越界目录、root 白名单之外的目录一律拒绝，符号链接不被打进包里；
 *   <li>不会污染工作区：导出过程只读，源目录内容与数量保持不变。
 * </ul>
 */
class WorkspaceExportServiceTest {

    @TempDir
    Path base;

    private WorkspaceExportService service() {
        return new WorkspaceExportService(new FileService(new HarnessProperties()));
    }

    private WorkspaceExportService service(HarnessProperties props) {
        return new WorkspaceExportService(new FileService(props));
    }

    /** 解出压缩包内容：条目路径 → 字节（目录条目为 null）。 */
    private Map<String, byte[]> unzip(byte[] archive) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    out.put(entry.getName(), null);
                    continue;
                }
                out.put(entry.getName(), in.readAllBytes());
            }
        }
        return out;
    }

    private Path sampleTree() throws Exception {
        Path root = base.resolve("demo-ws");
        Files.createDirectories(root.resolve("src/main"));
        Files.createDirectories(root.resolve("empty-dir"));
        Files.writeString(root.resolve("README.md"), "# hello\n");
        Files.writeString(root.resolve("src/main/App.java"), "class App {}\n");
        Files.writeString(root.resolve("中文 文件名.txt"), "中文内容\n");
        Files.write(root.resolve("logo.bin"), new byte[] {0, 1, 2, (byte) 0xff});
        return root;
    }

    @Test
    void 导出保留目录结构与文件内容() throws Exception {
        Path root = sampleTree();
        WorkspaceExportService service = service();
        WorkspaceExportService.ExportPlan plan = service.plan(root.toString(), null, true);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WorkspaceExportService.ExportSummary summary = service.write(plan, out);

        Map<String, byte[]> entries = unzip(out.toByteArray());
        assertEquals("demo-ws/", plan.archiveRoot() + "/");
        assertTrue(entries.containsKey("demo-ws/README.md"));
        assertTrue(entries.containsKey("demo-ws/src/main/App.java"));
        assertEquals("# hello\n", new String(entries.get("demo-ws/README.md"), StandardCharsets.UTF_8));
        // 中文文件名与二进制内容都必须原样带出
        assertEquals("中文内容\n", new String(entries.get("demo-ws/中文 文件名.txt"), StandardCharsets.UTF_8));
        assertArrayEqualsBytes(entries.get("demo-ws/logo.bin"));
        // 空目录也要在包里体现，否则用户看不出原目录结构
        assertTrue(entries.containsKey("demo-ws/empty-dir/"));
        assertEquals(4, summary.getFiles());
        assertEquals("demo-ws", summary.getArchiveRoot());
    }

    private void assertArrayEqualsBytes(byte[] actual) {
        assertEquals(4, actual.length);
        assertEquals(0, actual[0]);
        assertEquals((byte) 0xff, actual[3]);
    }

    @Test
    void 默认排除构建产物与依赖目录() throws Exception {
        Path root = sampleTree();
        Files.createDirectories(root.resolve("node_modules/pkg"));
        Files.createDirectories(root.resolve(".git/objects"));
        Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(root.resolve("node_modules/pkg/index.js"), "module.exports = 1\n");
        Files.writeString(root.resolve(".git/objects/x"), "git\n");
        Files.writeString(root.resolve("target/classes/App.class"), "class\n");

        WorkspaceExportService service = service();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(service.plan(root.toString(), null, true), out);

        Map<String, byte[]> entries = unzip(out.toByteArray());
        assertFalse(entries.keySet().stream().anyMatch(k -> k.contains("node_modules")));
        assertFalse(entries.keySet().stream().anyMatch(k -> k.contains(".git")));
        assertFalse(entries.keySet().stream().anyMatch(k -> k.contains("target/")));
        // 关闭排除后应能带出这些目录（选项确实生效，而非硬编码过滤）
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        service.write(service.plan(root.toString(), null, false), out2);
        Map<String, byte[]> entries2 = unzip(out2.toByteArray());
        assertTrue(entries2.containsKey("demo-ws/node_modules/pkg/index.js"));
    }

    @Test
    void 可只导出子目录() throws Exception {
        Path root = sampleTree();
        WorkspaceExportService service = service();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(service.plan(root.toString(), "src", true), out);

        Map<String, byte[]> entries = unzip(out.toByteArray());
        // 子目录导出时，包内顶层就是该子目录名
        assertTrue(entries.containsKey("src/main/App.java"));
        assertFalse(entries.containsKey("demo-ws/README.md"));
    }

    @Test
    void 越界目录被拒绝() throws Exception {
        Path root = sampleTree();
        Path outside = base.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret\n");

        WorkspaceExportService service = service();
        // 目标目录跳到工作区之外（无论相对 ../ 还是绝对路径）都必须拒绝
        assertThrows(BizException.class, () -> service.plan(root.toString(), "../outside", true));
        assertThrows(BizException.class, () -> service.plan(root.toString(), outside.toString(), true));
    }

    @Test
    void 白名单之外的工作区被拒绝() throws Exception {
        Path root = sampleTree();
        HarnessProperties props = new HarnessProperties();
        props.setFileRoots(List.of(base.resolve("allowed").toString()));
        WorkspaceExportService service = service(props);
        // 导出与编辑器共用同一套 root 白名单：配置后不能成为更宽松的旁路
        assertThrows(BizException.class, () -> service.plan(root.toString(), null, true));
    }

    @Test
    void 不跟随符号链接() throws Exception {
        Path root = base.resolve("demo-ws");
        Files.createDirectories(root);
        Path outside = base.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret\n");
        Files.writeString(root.resolve("normal.txt"), "ok\n");
        try {
            Files.createSymbolicLink(root.resolve("link-to-outside"), outside);
        } catch (Exception e) {
            return; // 环境不支持创建符号链接（Windows 非开发者模式），跳过
        }

        WorkspaceExportService service = service();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(service.plan(root.toString(), null, true), out);

        Map<String, byte[]> entries = unzip(out.toByteArray());
        assertTrue(entries.containsKey("demo-ws/normal.txt"));
        assertFalse(entries.containsKey("demo-ws/secret.txt"));
    }

    @Test
    void 导出不修改工作区内容() throws Exception {
        Path root = sampleTree();
        List<String> before = listPaths(root);
        WorkspaceExportService service = service();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(service.plan(root.toString(), null, true), out);
        assertEquals(before, listPaths(root));
        assertEquals("# hello\n", Files.readString(root.resolve("README.md")));
    }

    private List<String> listPaths(Path root) throws Exception {
        List<String> paths = new ArrayList<>();
        try (var stream = Files.walk(root)) {
            stream.forEach(p -> paths.add(root.relativize(p).toString()));
        }
        paths.sort(String::compareTo);
        return paths;
    }

    @Test
    void 空目录也能导出成可解压的空包() throws Exception {
        Path root = base.resolve("empty-ws");
        Files.createDirectories(root);
        WorkspaceExportService service = service();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WorkspaceExportService.ExportSummary summary = service.write(service.plan(root.toString(), null, true), out);

        assertEquals(0, summary.getFiles());
        Map<String, byte[]> entries = unzip(out.toByteArray());
        assertTrue(entries.containsKey("empty-ws/"));
    }

    @Test
    void 条目名清洗掉越界写法() {
        // 供生成侧防御 Zip Slip：用户在本地解压时不应被写到目标目录之外
        assertEquals("passwd", WorkspaceExportService.sanitizeEntryName("../../etc/passwd"));
        assertEquals("ws", WorkspaceExportService.sanitizeEntryName("..\\..\\ws"));
        assertEquals("a_b", WorkspaceExportService.sanitizeEntryName("a\nb"));
        assertEquals("demo", WorkspaceExportService.sanitizeEntryName(".demo"));
        // 全为非法字符（如纯点）时清洗结果为空，由调用方兜底为 workspace
        assertEquals("", WorkspaceExportService.sanitizeEntryName(".."));
        assertEquals("", WorkspaceExportService.sanitizeEntryName(null));
    }
}
