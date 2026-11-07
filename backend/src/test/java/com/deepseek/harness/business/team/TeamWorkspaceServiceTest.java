package com.deepseek.harness.business.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 项目群目录服务的安全边界。
 *
 * <p>这块代码决定「删除时会不会删错目录」，是整个团队协作功能里唯一具备
 * 破坏性能力的地方（递归删除）。因此测试重点不是「能不能建目录」，
 * 而是「非群目录一律不许碰」——宁可少删，不能删错。
 */
class TeamWorkspaceServiceTest {

    @TempDir
    Path tempRoot;

    private TeamWorkspaceService service;

    @BeforeEach
    void setUp() {
        HarnessProperties props = new HarnessProperties();
        props.setTeamWorkDir(tempRoot.toString());
        service = new TeamWorkspaceService(props);
    }

    @AfterEach
    void tearDown() {
        // 临时目录由 @TempDir 清理
    }

    /** 建群要把 shared/ 与 sandbox/ 都建出来：后续产物中转与沙箱都依赖这两个目录。 */
    @Test
    void 建群创建共享区与沙箱父目录() {
        String uuid = "0f4b0f6e-1111-4222-8333-444455556666";
        Path root = service.createGroupDirs(uuid);
        assertTrue(Files.isDirectory(root.resolve(TeamWorkspaceService.SHARED_DIR)));
        assertTrue(Files.isDirectory(root.resolve(TeamWorkspaceService.SANDBOX_DIR)));
    }

    /** 非 UUID 的名字不能用来建目录：拼路径的入口必须只接受后端生成的值。 */
    @Test
    void 非UUID拒绝建目录() {
        BizException e = org.junit.jupiter.api.Assertions.assertThrows(
                BizException.class, () -> service.createGroupDirs("../../etc"));
        assertTrue(e.getMessage().contains("非法") || e.getMessage().contains("越界"));
    }

    /** 空值同样拒绝（fail-closed，而不是退化成「用当前目录」）。 */
    @Test
    void 空uuid拒绝建目录() {
        org.junit.jupiter.api.Assertions.assertThrows(BizException.class, () -> service.createGroupDirs(""));
    }

    /** 沙箱目录必须落在群目录之内，且按 roleKey 隔离。 */
    @Test
    void 沙箱按角色隔离() {
        String uuid = "0f4b0f6e-1111-4222-8333-444455556666";
        Path root = service.createGroupDirs(uuid);
        Path coder = service.ensureSandbox(root, TeamRoles.CODER);
        Path tester = service.ensureSandbox(root, TeamRoles.TESTER);
        assertTrue(coder.startsWith(root));
        assertTrue(tester.startsWith(root));
        assertEquals("coder", coder.getFileName().toString());
        org.junit.jupiter.api.Assertions.assertNotEquals(coder, tester);
    }

    /**
     * roleKey 必须同时过「字符白名单」与「角色表」两道关。
     *
     * <p>这是防路径穿越的关键：{@code ../other} 这类值一旦被拼进路径，
     * 某个角色就能读写到别人的沙箱。
     */
    @Test
    void 非法roleKey拒绝建沙箱() {
        Path root = service.createGroupDirs("0f4b0f6e-1111-4222-8333-444455556666");
        org.junit.jupiter.api.Assertions.assertThrows(
                BizException.class, () -> service.ensureSandbox(root, "../../etc"));
        org.junit.jupiter.api.Assertions.assertThrows(
                BizException.class, () -> service.ensureSandbox(root, "unknown_role"));
        org.junit.jupiter.api.Assertions.assertThrows(BizException.class, () -> service.ensureSandbox(root, ""));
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
        String uuid = "0f4b0f6e-1111-4222-8333-444455556666";
        Path root = service.createGroupDirs(uuid);
        Path sandbox = service.ensureSandbox(root, TeamRoles.CODER);
        Files.writeString(sandbox.resolve("a.txt"), "x");
        Files.writeString(service.sharedDir(root).resolve("b.md"), "y");

        service.deleteGroupDir(uuid);

        org.junit.jupiter.api.Assertions.assertFalse(Files.exists(root), "群目录应被整体删除");
        assertTrue(Files.isDirectory(tempRoot), "父目录不该被删掉");
    }

    /** isTeamPath 只对父目录之内的路径返回 true。 */
    @Test
    void 判断路径是否属于团队目录() {
        String uuid = "0f4b0f6e-1111-4222-8333-444455556666";
        Path root = service.createGroupDirs(uuid);
        assertTrue(service.isTeamPath(root.toString()));
        org.junit.jupiter.api.Assertions.assertFalse(
                service.isTeamPath(tempRoot.getParent().toString()));
        org.junit.jupiter.api.Assertions.assertFalse(service.isTeamPath(""));
        org.junit.jupiter.api.Assertions.assertFalse(service.isTeamPath(null));
    }
}
