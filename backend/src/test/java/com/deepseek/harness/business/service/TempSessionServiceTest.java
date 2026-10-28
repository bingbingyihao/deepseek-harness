package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 临时会话目录管理的测试。
 *
 * <p>重点覆盖「删除」这条最危险的路径：临时目录是递归删除的，一旦目录名校验被放宽，
 * 删掉的就不是一个会话的产物，而可能是父目录之外的整棵目录树。
 */
class TempSessionServiceTest {

    @TempDir
    Path tempRoot;

    private HarnessProperties props;
    private TempSessionService service;
    private Path parentDir;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        // 把临时父目录指向本轮测试的独立目录，避免污染真实数据目录
        parentDir = tempRoot.resolve("temp_dir");
        props.setTempSessionDir(parentDir.toString());
        service = new TempSessionService(props);
    }

    @Test
    void 父目录取配置值并规范化() {
        assertEquals(parentDir.toAbsolutePath().normalize(), service.parentDir());
    }

    @Test
    void 创建目录使用会话uuid作为目录名() {
        String uuid = UUID.randomUUID().toString();
        Path dir = service.createWorkDir(uuid);

        assertEquals(parentDir.toAbsolutePath().normalize().resolve(uuid), dir);
        assertTrue(Files.isDirectory(dir), "应创建出工作目录");
    }

    @Test
    void 创建时拒绝非uuid入参() {
        // 路径拼接注入的各种写法都必须被挡住
        for (String bad : new String[] {"../escape", "..", "a/b", "", "  ", "not-a-uuid", "../../etc"}) {
            assertThrows(BizException.class, () -> service.createWorkDir(bad), "应拒绝非法会话标识: " + bad);
        }
        assertFalse(Files.exists(parentDir.resolve("..").normalize().resolve("escape")), "不应在父目录之外创建目录");
    }

    @Test
    void 删除会递归清理该会话目录() throws IOException {
        String uuid = UUID.randomUUID().toString();
        Path dir = service.createWorkDir(uuid);
        Files.writeString(dir.resolve("a.txt"), "hello");
        Files.createDirectories(dir.resolve("sub"));
        Files.writeString(dir.resolve("sub").resolve("b.txt"), "world");

        service.deleteWorkDir(uuid);

        assertFalse(Files.exists(dir), "临时会话目录应被递归删除");
        assertTrue(Files.isDirectory(parentDir), "父目录必须保留");
    }

    /**
     * 核心回归：目录名为 {@code ..} 时不得删除父目录的上级目录。
     *
     * <p>删除入参来自 {@code workspace.path} 的最后一段，而工作区路径可由用户指定为任意值。
     * 只做 {@code startsWith(parent)} 校验时，{@code parent.resolve("..")} 归一化后是
     * {@code parent.getParent()}——它仍以 parent 开头（字符串前缀相同），校验通过，
     * 随后 {@code Files.walk} 会把父目录之外的内容全部删掉。
     */
    @Test
    void 删除拒绝父目录之外的目录名() throws IOException {
        Path outer = parentDir.getParent();
        Path sentinel = outer.resolve("sentinel.txt");
        Files.createDirectories(parentDir);
        Files.writeString(sentinel, "must survive");

        for (String bad : new String[] {"..", "../", "../..", "a/../../..", "/etc", "not-a-uuid"}) {
            service.deleteWorkDir(bad);
            assertTrue(Files.exists(sentinel), "删除 " + bad + " 时不应动到父目录之外的哨兵文件");
            assertTrue(Files.isDirectory(parentDir), "父目录本身不能被删除");
        }
    }

    @Test
    void 删除不存在的合法uuid不报错() {
        // 幂等：重复删除或目录本就不存在时应当静默成功
        service.deleteWorkDir(UUID.randomUUID().toString());
    }

    @Test
    void 删除空入参直接返回() {
        service.deleteWorkDir(null);
        service.deleteWorkDir("  ");
    }

    @Test
    void 识别临时路径() {
        String uuid = UUID.randomUUID().toString();
        Path dir = service.createWorkDir(uuid);

        assertTrue(service.isTempPath(dir.toString()), "临时会话目录应被识别为临时路径");
        assertTrue(service.isTempPath(dir.resolve("nested").toString()), "子路径同样属于临时范围");
        assertFalse(service.isTempPath(tempRoot.resolve("project").toString()), "外部项目目录不应被当成临时路径");
        assertFalse(service.isTempPath(null));
        assertFalse(service.isTempPath("  "));
    }
}
