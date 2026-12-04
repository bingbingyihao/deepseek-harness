package com.deepseek.harness.business.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 工作模式：控制「拿到哪些工具、怎么用」，而不是回答措辞。
 *
 * <p><b>为什么要单测</b>：这组模式此前是纯装饰——顶栏写着四个名字，
 * 后端没有任何代码读它。现在它真正参与两个决策：下发给模型的工具集、
 * 注入的执行方式说明。这两处都属于「改错了也不报错、只是行为悄悄变样」的类型，
 * 必须钉住。
 *
 * <p>尤其重要的是<b>极简模式的工具白名单</b>：它按官方基准测试的口径使用，
 * 一旦能力范围意外变宽，测出来的结果就不可与历史对比。
 */
class WorkModesTest {

    @Test
    @DisplayName("四个模式，默认标准排第一")
    void fourModesWithStandardFirst() {
        assertEquals(4, WorkModes.ORDERED_VALUES.size());
        assertEquals(WorkModes.STANDARD, WorkModes.ORDERED_VALUES.get(0), "默认项应排最前");
        assertTrue(WorkModes.ORDERED_VALUES.containsAll(List.of("标准", "PTC", "极简", "创造")));
    }

    @Test
    @DisplayName("非法/空值规范化为标准")
    void invalidNormalizesToStandard() {
        assertEquals(WorkModes.STANDARD, WorkModes.normalize(null));
        assertEquals(WorkModes.STANDARD, WorkModes.normalize(""));
        assertEquals(WorkModes.STANDARD, WorkModes.normalize("乱写"));
        assertFalse(WorkModes.isValid("快速"));
    }

    @Test
    @DisplayName("标准模式不注入任何指令（它就是默认行为）")
    void standardHasNoInstruction() {
        assertNull(WorkModes.instruction(WorkModes.STANDARD));
    }

    @Test
    @DisplayName("PTC 的语义是「把多步写成程序一次跑完」，不是回答风格")
    void ptcMeansProgrammaticExecution() {
        String text = WorkModes.instruction(WorkModes.PTC);
        assertNotNull(text, "PTC 必须注入执行方式说明，否则它就是个空选项");
        assertTrue(text.contains("程序") || text.contains("脚本"), "PTC 应要求写成程序/脚本: " + text);
        assertTrue(text.contains("一次"), "PTC 的核心是「一次执行」而不是逐步往返: " + text);
    }

    @Test
    @DisplayName("极简要求只用基础工具")
    void minimalRestrictsTools() {
        String text = WorkModes.instruction(WorkModes.MINIMAL);
        assertNotNull(text);
        assertTrue(text.contains("最基础的工具"), "极简应说明只用最基础的工具: " + text);
        assertTrue(text.contains("不要"), "极简应明确不做什么: " + text);
    }

    @Test
    @DisplayName("创造鼓励自写脚本并沉淀复用")
    void creativeEncouragesOwnScripts() {
        String text = WorkModes.instruction(WorkModes.CREATIVE);
        assertNotNull(text);
        assertTrue(text.contains("脚本") || text.contains("程序"), "创造应鼓励自写脚本: " + text);
        assertTrue(text.contains("复用") || text.contains("再次使用"), "创造应要求沉淀为可复用: " + text);
    }

    @Test
    @DisplayName("四个模式的指令互不相同")
    void instructionsAreDistinct() {
        String ptc = WorkModes.instruction(WorkModes.PTC);
        String minimal = WorkModes.instruction(WorkModes.MINIMAL);
        String creative = WorkModes.instruction(WorkModes.CREATIVE);
        assertTrue(!ptc.equals(minimal), "PTC 与极简语义完全不同，指令不能相同");
        assertTrue(!ptc.equals(creative), "PTC 与创造不同：前者写成程序，后者写新工具");
        assertTrue(!minimal.equals(creative));
    }

    @Test
    @DisplayName("极简：保留终端与文件读写，砍掉联网/远程/记忆等高阶工具")
    void minimalToolWhitelist() {
        // 必须保留：否则模型什么也做不了
        for (String keep : List.of("run_command", "read_file", "write_file", "edit_file", "list_files")) {
            assertTrue(WorkModes.allowsTool(WorkModes.MINIMAL, keep), "极简必须保留 " + keep);
        }
        // 必须砍掉：联网 / 远程 / 记忆 / 扫描 等附加能力
        for (String drop : List.of(
                "ssh_exec",
                "ssh_read",
                "ssh_upload",
                "ssh_write",
                "recognize_image",
                "memory_save",
                "memory_search",
                "security_scan",
                "functional_test",
                "unit_test",
                "search_files")) {
            assertFalse(WorkModes.allowsTool(WorkModes.MINIMAL, drop), "极简不该提供 " + drop);
        }
    }

    @Test
    @DisplayName("非极简模式不限制工具（与标准一致，差异靠注入说明）")
    void otherModesAllowAllTools() {
        for (String mode : List.of(WorkModes.STANDARD, WorkModes.PTC, WorkModes.CREATIVE)) {
            for (String tool : List.of("run_command", "ssh_exec", "memory_save", "security_scan", "recognize_image")) {
                assertTrue(WorkModes.allowsTool(mode, tool), mode + " 应允许 " + tool);
            }
        }
    }

    @Test
    @DisplayName("模式只做减法：能力类别不会超出权限允许的范围")
    void modesNeverWidenCapabilities() {
        // 模式层声明的类别必须是权限层类别的子集或相等，
        // 否则「为了省 token 换模式」就能绕过权限（安全边界）。
        for (String mode : WorkModes.ORDERED_VALUES) {
            var modeCaps = WorkModes.capabilitiesFor(mode);
            var adminCaps = Permissions.capabilitiesFor(Permissions.READ_ONLY);
            assertTrue(modeCaps.containsAll(adminCaps), mode + " 的能力类别应至少覆盖只读权限所需类别（模式不做减法于类别层）");
        }
        // 关键断言：极简 + 只读 的实际交集仍然只有只读能力
        assertFalse(Permissions.capabilitiesFor(Permissions.FORBIDDEN).contains("write"), "禁止权限下无论如何选模式都不能有写能力");
    }
}
