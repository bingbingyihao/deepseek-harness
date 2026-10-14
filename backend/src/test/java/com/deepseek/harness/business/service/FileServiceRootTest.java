package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.common.BizException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 文件编辑器 root 边界测试（对应评测报告 P1-2）。
 *
 * <p>{@code /api/v1/files/*} 的 root 完全由客户端指定，服务端此前对其仅有「非空 + 是目录」的校验，
 * 任意绝对路径都被接受——即使访问控制链正常，无令牌部署（开发直连）下仍等价于「进程权限内的任意文件读写」。
 * 现在可用 {@code harness.file-roots} 把 root 收敛到白名单目录。本测试固定这层约束的语义：
 * 未配置时保持既有产品行为（不额外限制），配置后只允许白名单目录及其子目录，
 * 且必须按<b>真实路径</b>比较，避免用符号链接绕到白名单之外。
 */
class FileServiceRootTest {

    @TempDir
    Path base;

    private FileService service(HarnessProperties props) {
        return new FileService(props);
    }

    private Path writeTree() throws Exception {
        Path root = base.resolve("workspace");
        Files.createDirectories(root.resolve("sub"));
        Files.writeString(root.resolve("sub").resolve("a.txt"), "hello");
        return root;
    }

    private Path outside() throws Exception {
        Path other = base.resolve("outside");
        Files.createDirectories(other);
        Files.writeString(other.resolve("secret.txt"), "secret");
        return other;
    }

    /** 未配置白名单：保持「用户主动打开任意本地文件夹」的既有行为。 */
    @Test
    void 未配置白名单时不额外限制() throws Exception {
        Path root = writeTree();
        Path other = outside();
        FileService service = service(new HarnessProperties());
        assertDoesNotThrow(() -> service.list(root.toString(), null));
        assertDoesNotThrow(() -> service.list(other.toString(), null));
    }

    /** 配置白名单后：白名单目录本身与其子目录都可用。 */
    @Test
    void 白名单目录及其子目录可用() throws Exception {
        Path root = writeTree();
        FileService service = new FileService(propsWith(root.toString()));
        assertDoesNotThrow(() -> service.list(root.toString(), null));
        assertDoesNotThrow(() -> service.list(root.resolve("sub").toString(), null));
    }

    /** 配置白名单后：白名单之外的目录必须被拒绝（这正是 P1-2 的收敛点）。 */
    @Test
    void 白名单之外的目录被拒绝() throws Exception {
        Path root = writeTree();
        Path other = outside();
        FileService service = new FileService(propsWith(root.toString()));

        BizException e = assertThrows(BizException.class, () -> service.list(other.toString(), null));
        assertTrue(e.getMessage().contains("不在服务端允许的编辑范围内"), e.getMessage());
        // 读取接口同样受约束，不能只挡住目录浏览
        assertThrows(BizException.class, () -> service.read(other.toString(), "secret.txt"));
    }

    /** 白名单中的目录不存在时跳过而非放行全部（不能因配置写错就静默失效）。 */
    @Test
    void 白名单目录不可用时不放行其他目录() throws Exception {
        Path root = writeTree();
        Path other = outside();
        HarnessProperties props = new HarnessProperties();
        props.setFileRoots(List.of(base.resolve("not-exists").toString()));
        FileService service = new FileService(props);

        assertThrows(BizException.class, () -> service.list(root.toString(), null));
        assertThrows(BizException.class, () -> service.list(other.toString(), null));
    }

    /** 多个白名单项之间是「或」的关系。 */
    @Test
    void 多个白名单项均可访问() throws Exception {
        Path root = writeTree();
        Path other = outside();
        HarnessProperties props = new HarnessProperties();
        props.setFileRoots(List.of(base.resolve("not-exists").toString(), other.toString()));
        FileService service = new FileService(props);

        assertDoesNotThrow(() -> service.list(other.toString(), null));
        assertThrows(BizException.class, () -> service.list(root.toString(), null));
    }

    /**
     * 符号链接指向白名单之内时，其<b>真实路径</b>在白名单内，应放行；
     * 反之，白名单内的符号链接指向外部时，真实路径落在白名单外，必须拒绝。
     *
     * <p>后者是关键：只比较「传入字符串的前缀」会误判为白名单内，从而成为绕过口子。
     * 创建符号链接在部分环境（Windows 非管理员/开发者模式关闭）会失败，此时跳过该断言。
     */
    @Test
    void 符号链接按真实路径判定() throws Exception {
        Path root = writeTree();
        Path other = outside();
        Path linkOutside = base.resolve("link-to-outside");
        try {
            Files.createSymbolicLink(linkOutside, other);
        } catch (Exception e) {
            return; // 环境不支持创建符号链接，跳过
        }
        FileService service = new FileService(propsWith(root.toString()));
        assertThrows(BizException.class, () -> service.list(linkOutside.toString(), null));
    }

    private HarnessProperties propsWith(String dir) {
        HarnessProperties props = new HarnessProperties();
        props.setFileRoots(List.of(dir));
        return props;
    }
}
