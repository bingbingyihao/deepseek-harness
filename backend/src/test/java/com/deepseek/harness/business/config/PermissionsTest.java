package com.deepseek.harness.business.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.tool.ToolRegistry;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 权限策略 fail-closed 行为测试：未知/脏值一律不得暴露任何工具。 */
class PermissionsTest {

    @Test
    void 合法值均可识别() {
        assertTrue(Permissions.isValid(Permissions.FORBIDDEN));
        assertTrue(Permissions.isValid(Permissions.READ_ONLY));
        assertTrue(Permissions.isValid(Permissions.ASK));
        assertTrue(Permissions.isValid(Permissions.ALLOW_ALL));
    }

    @Test
    void 非法值一律拒绝() {
        assertFalse(Permissions.isValid(null));
        assertFalse(Permissions.isValid(""));
        assertFalse(Permissions.isValid("自动"));
        assertFalse(Permissions.isValid("Ask"));
        assertFalse(Permissions.isValid("全部"));
        assertFalse(Permissions.isValid("全允许"));
    }

    @Test
    void 只读仅暴露信息与读类() {
        assertEquals(
                Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ),
                Permissions.capabilitiesFor(Permissions.READ_ONLY));
    }

    @Test
    void ask与全部允许暴露全部() {
        Set<String> expected = Set.of(ToolRegistry.CAP_INFO, ToolRegistry.CAP_READ, ToolRegistry.CAP_WRITE);
        assertEquals(expected, Permissions.capabilitiesFor(Permissions.ASK));
        assertEquals(expected, Permissions.capabilitiesFor(Permissions.ALLOW_ALL));
    }

    @Test
    void 禁止与未知值均不暴露工具_fail_closed() {
        assertEquals(Set.of(), Permissions.capabilitiesFor(Permissions.FORBIDDEN));
        assertEquals(Set.of(), Permissions.capabilitiesFor(null));
        assertEquals(Set.of(), Permissions.capabilitiesFor(""));
        assertEquals(Set.of(), Permissions.capabilitiesFor("随便什么脏数据"));
    }

    @Test
    void ask语义仅匹配自动Ask() {
        assertTrue(Permissions.requiresAsk(Permissions.ASK));
        assertFalse(Permissions.requiresAsk(Permissions.ALLOW_ALL));
        assertFalse(Permissions.requiresAsk(Permissions.READ_ONLY));
        assertFalse(Permissions.requiresAsk(Permissions.FORBIDDEN));
    }
}
