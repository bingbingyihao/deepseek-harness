package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.config.VersionControlProperties;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 排除规则 / 超限降级 / 停止跟踪 / gc 的行为契约测试（真实调用 git）。
 *
 * <p>注意构造顺序：目标文件必须在 {@code beginTurn} <b>之后</b>才写入工作区。
 * 否则它们会被 {@code beginTurn} 的「基线快照」一并收走，后续 {@code endTurn} 反而
 * 没有变更可提交——那样测到的就不是「一轮内新增大量文件」这条路径了。
 */
class VersionExcludeAndDegradeTest {

    private VersionControlService service(Path baseDir, VersionControlProperties props) {
        HarnessProperties harness = new HarnessProperties();
        harness.setDataDir(baseDir.getParent().resolve("data").toString());
        props.setEnabled(true);
        props.setDir(baseDir.toString());
        props.setTimeoutSeconds(60);
        return new VersionControlService(harness, props);
    }

    private VersionControlService plain(Path baseDir) {
        return service(baseDir, new VersionControlProperties());
    }

    private long repoKb(Path vcDir) throws Exception {
        try (var walk = Files.walk(vcDir)) {
            return walk.filter(Files::isRegularFile)
                            .mapToLong(p -> {
                                try {
                                    return Files.size(p);
                                } catch (Exception e) {
                                    return 0;
                                }
                            })
                            .sum()
                    / 1024;
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> filesOf(VersionControlService svc, Path ws, Map<String, Object> commit) {
        return (List<Map<String, Object>>) svc.commitDetail(ws.toString(), String.valueOf(commit.get("hash")))
                .get("files");
    }

    private List<String> pathsOf(List<Map<String, Object>> files) {
        return files.stream().map(f -> String.valueOf(f.get("path"))).toList();
    }

    @Test
    @DisplayName("依赖/构建产物目录不进快照，且不计入变更文件数")
    void 依赖目录不进快照也不计数(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        VersionControlService service = plain(temp.resolve("vc"));
        if (!service.gitAvailable()) {
            return;
        }
        service.beginTurn(1L, workspace.toString());

        // 本轮内制造：1 个源码 + 1200 个依赖/构建产物（内容各不相同，避免 git 按内容去重）
        Files.writeString(workspace.resolve("App.java"), "class App { int x; }\n", StandardCharsets.UTF_8);
        for (String dir : List.of(
                "node_modules/pkg",
                "frontend/node_modules/react",
                "target/classes",
                "dist/assets",
                "vendor/lib",
                "Pods/Thing",
                ".terraform/modules")) {
            Path d = workspace.resolve(dir);
            Files.createDirectories(d);
            for (int i = 0; i < 170; i++) {
                Files.writeString(d.resolve("f" + i + ".js"), "c" + i + "-" + dir, StandardCharsets.UTF_8);
            }
        }

        assertTrue(service.endTurn(1L, 1L, "改源码", workspace.toString()), "有源码变更应产生快照");

        var latest = service.commits(workspace.toString(), 0).get(0);
        List<String> paths = pathsOf(filesOf(service, workspace, latest));
        System.out.println("[排除] 本轮文件 = " + paths + " fileCount=" + latest.get("fileCount"));

        assertEquals(1, latest.get("fileCount"), "依赖目录不应计入变更文件数");
        assertEquals(List.of("App.java"), paths);
        assertNull(latest.get("skipped"), "未降级时不应有 skipped");
        for (String bad : List.of("node_modules", "target/", "dist/", "vendor/", "Pods/", ".terraform")) {
            assertFalse(paths.stream().anyMatch(p -> p.contains(bad)), bad + " 不应进快照");
        }
    }

    @Test
    @DisplayName("超过 max-files 时降级：仍产生快照，优先保留源码，并记录跳过数量")
    void 超限时降级而不是放弃(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);

        VersionControlProperties props = new VersionControlProperties();
        props.setMaxFiles(50);
        props.setDegradeOnMaxFiles(true);
        VersionControlService service = service(temp.resolve("vc"), props);
        if (!service.gitAvailable()) {
            return;
        }
        service.beginTurn(1L, workspace.toString()); // 空目录：不会产生基线提交

        // 本轮内新增 300 个源码 + 300 个未知后缀文件（共 600 > maxFiles）
        Files.createDirectories(workspace.resolve("src"));
        for (int i = 0; i < 300; i++) {
            Files.writeString(
                    workspace.resolve("src/S" + i + ".java"), "class S" + i + " {}\n", StandardCharsets.UTF_8);
            Files.writeString(workspace.resolve("blob" + i + ".weird"), "x" + i, StandardCharsets.UTF_8);
        }

        assertTrue(service.endTurn(1L, 1L, "大量文件", workspace.toString()), "超限时应降级提交，而不是放弃整轮快照");

        var latest = service.commits(workspace.toString(), 0).get(0);
        List<Map<String, Object>> files = filesOf(service, workspace, latest);
        System.out.println("[降级] fileCount=" + latest.get("fileCount") + " skipped=" + latest.get("skipped"));

        assertEquals(50, latest.get("fileCount"), "应只保留 maxFiles 个文件");
        assertEquals(550, latest.get("skipped"), "其余文件应记为 skipped");
        assertTrue(
                files.stream().allMatch(f -> String.valueOf(f.get("path")).endsWith(".java")),
                "降级应优先保留源码文件，实际：" + pathsOf(files));
    }

    @Test
    @DisplayName("关闭降级开关时，超限仍按原逻辑放弃本次快照")
    void 关闭降级则放弃快照(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        VersionControlProperties props = new VersionControlProperties();
        props.setMaxFiles(10);
        props.setDegradeOnMaxFiles(false);
        VersionControlService service = service(temp.resolve("vc"), props);
        if (!service.gitAvailable()) {
            return;
        }
        service.beginTurn(1L, workspace.toString());
        for (int i = 0; i < 100; i++) {
            Files.writeString(workspace.resolve("f" + i + ".java"), "class F" + i + " {}\n", StandardCharsets.UTF_8);
        }
        assertFalse(service.endTurn(1L, 1L, "超限", workspace.toString()), "关闭降级时应放弃快照");
    }

    @Test
    @DisplayName("超大文件被单独剔除，其余文件照常提交（不再因一个文件放弃整轮）")
    void 超大文件单独剔除(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        VersionControlService service = plain(temp.resolve("vc"));
        if (!service.gitAvailable()) {
            return;
        }
        service.beginTurn(1L, workspace.toString());

        Files.writeString(workspace.resolve("Small.java"), "class Small {}\n", StandardCharsets.UTF_8);
        // 超过 maxFileBytes（默认 5MB）
        Files.writeString(workspace.resolve("huge.bin"), "z".repeat(6 * 1024 * 1024), StandardCharsets.UTF_8);

        assertTrue(service.endTurn(1L, 1L, "写了个大文件", workspace.toString()), "正常文件应能产生快照");

        var latest = service.commits(workspace.toString(), 0).get(0);
        List<String> paths = pathsOf(filesOf(service, workspace, latest));
        System.out.println("[超大] 本轮文件 = " + paths + " skipped=" + latest.get("skipped"));
        assertTrue(paths.contains("Small.java"), "正常文件应照常提交");
        assertFalse(paths.contains("huge.bin"), "超大文件应被剔除");
        assertEquals(1, latest.get("skipped"), "超大文件应计入 skipped");
    }

    @Test
    @DisplayName("历史上已入库的依赖文件会被停止跟踪，且不以「删除」混进本轮改动")
    void 已入库依赖会被停止跟踪(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("App.java"), "class App {}\n", StandardCharsets.UTF_8);
        Path nm = workspace.resolve("node_modules/pkg");
        Files.createDirectories(nm);
        for (int i = 0; i < 20; i++) {
            Files.writeString(nm.resolve("m" + i + ".js"), "v" + i, StandardCharsets.UTF_8);
        }

        // 先用空排除规则把依赖入库（模拟规则收紧前的历史遗留）
        VersionControlProperties noExclude = new VersionControlProperties();
        noExclude.setExcludes(List.of());
        VersionControlService oldService = service(temp.resolve("vc"), noExclude);
        if (!oldService.gitAvailable()) {
            return;
        }
        oldService.beginTurn(1L, workspace.toString());
        oldService.endTurn(1L, 1L, "旧规则", workspace.toString());

        // 换回默认规则：新规则应把已入库的依赖摘掉
        VersionControlService newService = plain(temp.resolve("vc"));
        newService.beginTurn(1L, workspace.toString());
        Files.writeString(workspace.resolve("App.java"), "class App { int a; }\n", StandardCharsets.UTF_8);
        assertTrue(newService.endTurn(1L, 1L, "新规则", workspace.toString()));

        var latest = newService.commits(workspace.toString(), 0).get(0);
        List<String> paths = pathsOf(filesOf(newService, workspace, latest));
        System.out.println("[停止跟踪] 本轮文件 = " + paths);
        assertTrue(paths.contains("App.java"));
        assertFalse(
                paths.stream().anyMatch(p -> p.contains("node_modules")), "已入库的依赖应被摘出索引，且不应以「删除」出现在本轮改动里，实际：" + paths);

        // rm --cached 只改索引，绝不删磁盘文件
        assertTrue(Files.exists(nm.resolve("m0.js")), "rm --cached 不能删除磁盘文件");

        // 再提交一轮：依赖不应再次出现（确认已彻底停止跟踪，而非每轮重复摘）
        newService.beginTurn(1L, workspace.toString());
        Files.writeString(workspace.resolve("App.java"), "class App { int b; }\n", StandardCharsets.UTF_8);
        newService.endTurn(1L, 1L, "第三轮", workspace.toString());
        List<String> paths2 = pathsOf(filesOf(
                newService,
                workspace,
                newService.commits(workspace.toString(), 0).get(0)));
        System.out.println("[停止跟踪] 第三轮文件 = " + paths2);
        assertEquals(List.of("App.java"), paths2, "停止跟踪之后，依赖不应再出现在任何一轮改动里");
    }

    @Test
    @DisplayName("gc 可用且安全：不破坏历史，且不会「假装」回收仍被提交引用的对象")
    void gc可用且不破坏历史(@TempDir Path temp) throws Exception {
        Path workspace = temp.resolve("ws");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("App.java"), "class App {}\n", StandardCharsets.UTF_8);
        Path nm = workspace.resolve("node_modules/pkg");
        Files.createDirectories(nm);
        for (int i = 0; i < 300; i++) {
            Files.writeString(
                    nm.resolve("m" + i + ".js"), "content-" + i + "-" + "y".repeat(500), StandardCharsets.UTF_8);
        }

        // 先把依赖入库（历史遗留场景）
        VersionControlProperties noExclude = new VersionControlProperties();
        noExclude.setExcludes(List.of());
        VersionControlService oldService = service(temp.resolve("vc"), noExclude);
        if (!oldService.gitAvailable()) {
            return;
        }
        oldService.beginTurn(1L, workspace.toString());

        // 默认规则下再提交一轮：这批依赖被摘出索引，之后的快照不再包含它们
        VersionControlService newService = plain(temp.resolve("vc"));
        newService.beginTurn(1L, workspace.toString());
        Files.writeString(workspace.resolve("App.java"), "class App { int q; }\n", StandardCharsets.UTF_8);
        newService.endTurn(1L, 1L, "新规则", workspace.toString());

        int before = newService.commits(workspace.toString(), 0).size();
        var res = newService.gc(workspace.toString());
        System.out.println("[gc] freed=" + res.get("freedBytes") + " commitCount=" + res.get("commitCount"));

        // 关键契约：gc 不会动历史 —— 旧提交里仍然引用那些依赖对象，因此不应被回收。
        // （这一点必须写进测试：否则以后有人看到 freed=0 会误以为是 bug 而去「优化」，反而破坏历史）
        assertEquals(0L, ((Number) res.get("freedBytes")).longValue(), "仍被提交引用的对象不应被回收，freed 应为 0");
        assertEquals(before, newService.commits(workspace.toString(), 0).size(), "gc 不应删除任何快照");

        // 历史仍可正常读取（能打开基线那次提交的文件清单）
        var oldest = newService.commits(workspace.toString(), 0);
        String baselineHash = String.valueOf(oldest.get(oldest.size() - 1).get("hash"));
        assertFalse(newService.commitDetail(workspace.toString(), baselineHash).isEmpty(), "gc 之后旧快照仍应可读");

        // 可重复调用（幂等，不报错）
        var again = newService.gc(workspace.toString());
        assertEquals(0L, ((Number) again.get("freedBytes")).longValue());
    }
}
