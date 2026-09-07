package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.deepseek.harness.common.BizException;
import org.junit.jupiter.api.Test;

/** 附件 key 校验测试：../、绝对路径、.. 段等写法必须被拒绝。 */
class ObjectStorageKeyTest {

    @Test
    void 合法key正常通过() {
        assertEquals(
                "attachments/202609/a1b2-report.txt",
                ObjectStorageService.normalizeKey("attachments/202609/a1b2-report.txt"));
        assertEquals("a/./b", ObjectStorageService.normalizeKey("a\\/./b".replace("\\/", "/")));
    }

    @Test
    void 越界key被拒绝() {
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey("../secret.txt"));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey("a/../../secret.txt"));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey("/abs/path"));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey(".."));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey("a/.."));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey("a\\..\\b"));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey(""));
        assertThrows(BizException.class, () -> ObjectStorageService.normalizeKey(null));
    }

    @Test
    void 含两点但非路径段的文件名不受影响() {
        // 文件名内含连续两个点（如 v1..2.png）是合法对象名，不应被误杀
        assertEquals("v1..2.png", ObjectStorageService.normalizeKey("v1..2.png"));
        assertEquals("a/v1..2.png", ObjectStorageService.normalizeKey("a/v1..2.png"));
    }
}
