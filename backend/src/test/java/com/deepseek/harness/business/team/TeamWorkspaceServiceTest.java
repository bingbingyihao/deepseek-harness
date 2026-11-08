package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 群工作目录的安全边界。
 *
 * <p>这块代码决定「删除时会不会删错目录」，是整个协作功能里唯一具备
 * 破坏性能力的地方（递归删除）。因此测试重点不是「能不能建目录」，
 * 而是「非群目录一律不许碰」——宁可少删，不能删错。
 *
 * <p>与早期版本的区别：不再有 per-role 沙箱，因此这里也不再有「沙箱按角色隔离」的断言；
 * 取而代之的是「一个群一个目录」。
 */
class TeamWorkspaceServiceTest {

    private static final String UUID = "0f4b0f6e-1111-4222-8333-444455556666";

    @TempDir
    Path tempRoot;

    private TeamWorkspaceService service;

    @BeforeEach
    void setUp() {
        HarnessProperties props = new HarnessProperties();
        props.setTeamWorkDir(tempRoot.toString());
        service = new TeamWorkspaceService(props);
    }

    /** 建群要建出该群的工作目录（全群成员共用这一个）。 */
    @Test
    void 建群创建工作目录() {
        Path root = service.createGroupDir(UUID);
        assertTrue(Files.isDirectory(root));
        assertEquals(UUID, root.getFileName().toString());
        assertEquals(tempRoot.toAbsolutePath().normalize(), root.getParent());
    }

    /** 重复调用是幂等的：不会因为目录已存在而失败（用户手工删过目录也要能恢复）。 */
    @Test
    void 重复建目录幂等() {
        Path first = service.createGroupDir(UUID);
        Path second = service.createGroupDir(UUID);
        assertEquals(first, second);
        assertTrue(Files.isDirectory(second));
    }

    /** 非 UUID 的名字不能用来建目录：拼路径的入口必须只接受后端生成的值。 */
    @Test
    void 非UUID拒绝建目录() {
        BizException e = Assertions.assertThrows(BizException.class, () -> service.createGroupDir("../../etc"));
        assertTrue(e.getMessage().contains("非法") || e.getMessage().contains("越界"));
    }

    /** 空值同样拒绝（fail-closed，而不是退化成「用当前目录」）。 */
    @Test
    void 空uuid拒绝建目录() {
        Assertions.assertThrows(BizException.class, () -> service.createGroupDir(""));
        Assertions.assertThrows(BizException.class, () -> service.createGroupDir(null));
    }

    /**
     * 删除时只认 UUID 形态的目录名。
     *
     * <p>这条是回归测试：早期实现只做 {@code startsWith(parent)} 校验，一个名为 {@code ..}
     * 的条目会被 normalize 解析成父目录的上级——它仍以 parent 开头、校验通过，随后被递归删除。
     */
    @Test
    void 拒绝删除非群目录() throws Exception {
        Path victim = tempRoot.resolve("victim");
        Files.createDirectories(victim);
        Files.writeString(victim.resolve("keep.txt"), "must survive");

        // 各种想骗过校验的写法都必须被拦住
        service.deleteGroupDir("..");
        service.deleteGroupDir("victim");
        service.deleteGroupDir("../victim");
        service.deleteGroupDir("");

        assertTrue(Files.exists(victim.resolve("keep.txt")), "非群 UUID 的目录绝不能被删除");
    }

    /** 正常删除：群目录（含子目录与文件）被整体清掉，父目录保留。 */
    @Test
    void 删除群目录清理其内容() throws Exception {
        Path root = service.createGroupDir(UUID);
        Files.createDirectories(root.resolve("notes"));
        Files.writeString(root.resolve("a.txt"), "x");
        Files.writeString(root.resolve("notes/b.md"), "y");

        service.deleteGroupDir(UUID);

        assertFalse(Files.exists(root), "群目录应被整体删除");
        assertTrue(Files.isDirectory(tempRoot), "父目录不该被删掉");
    }

    /** isTeamPath 只对父目录之内的路径返回 true。 */
    @Test
    void 判断路径是否属于群目录() {
        Path root = service.createGroupDir(UUID);
        assertTrue(service.isTeamPath(root.toString()));
        assertFalse(service.isTeamPath(tempRoot.getParent().toString()));
        assertFalse(service.isTeamPath(""));
        assertFalse(service.isTeamPath(null));
    }

    /** 未配置 team-work-dir 时落到数据目录下的 teams（不散落到当前工作目录）。 */
    @Test
    void 未配置时落到数据目录() {
        HarnessProperties props = new HarnessProperties();
        props.setTeamWorkDir("");
        props.setDataDir(tempRoot.toString());
        TeamWorkspaceService fallback = new TeamWorkspaceService(props);
        Path parent = fallback.parentDir();
        assertTrue(parent.endsWith("teams"), "默认父目录应为 <data-dir>/teams，实际：" + parent);
        assertEquals(tempRoot.toAbsolutePath().normalize(), parent.getParent());
    }
}
