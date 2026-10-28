package com.deepseek.harness.business.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.tool.RemoteRisk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 服务器命令执行策略（{@link RemotePolicies}）的 fail-closed 行为测试。
 *
 * <p>这条配置直接决定「生产服务器上的命令要不要问用户一句」，配错方向的后果是静默放行。
 * 因此这里把三条底线逐条钉死：
 *
 * <ol>
 *   <li>未知/空/脏值一律等价于最保守的「逐条确认」，绝不能被解释成放宽。
 *   <li>禁止规则命中的命令<b>任何策略下都需要确认</b>（工具层还会硬拦截执行）。
 *   <li>「只读自动」只放行确定只读的命令；无法判级的命令按需确认处理。
 * </ol>
 */
class RemotePoliciesTest {

    @Test
    @DisplayName("三个合法取值均可识别")
    void 合法值均可识别() {
        assertTrue(RemotePolicies.isValid(RemotePolicies.ASK_EACH));
        assertTrue(RemotePolicies.isValid(RemotePolicies.AUTO_READ));
        assertTrue(RemotePolicies.isValid(RemotePolicies.ALLOW_ALL));
    }

    @Test
    @DisplayName("非法值与空值一律拒绝")
    void 非法值一律拒绝() {
        assertFalse(RemotePolicies.isValid(null));
        assertFalse(RemotePolicies.isValid(""));
        assertFalse(RemotePolicies.isValid("统一"));
        assertFalse(RemotePolicies.isValid("allow_all"));
        assertFalse(RemotePolicies.isValid("Ask"));
    }

    @Test
    @DisplayName("未知策略归一化到最保守的逐条确认")
    void 未知策略归一化为逐条确认() {
        assertEquals(RemotePolicies.ASK_EACH, RemotePolicies.normalize(null));
        assertEquals(RemotePolicies.ASK_EACH, RemotePolicies.normalize(""));
        assertEquals(RemotePolicies.ASK_EACH, RemotePolicies.normalize("脏数据"));
        assertEquals(RemotePolicies.ALLOW_ALL, RemotePolicies.normalize(RemotePolicies.ALLOW_ALL));
    }

    @Test
    @DisplayName("逐条确认下所有等级都需要确认")
    void 逐条确认下全部需要确认() {
        for (String level :
                new String[] {RemoteRisk.READ, RemoteRisk.CHANGE, RemoteRisk.DANGEROUS, RemoteRisk.BLOCKED}) {
            assertTrue(
                    RemotePolicies.requiresAsk(RemotePolicies.ASK_EACH, level),
                    RemotePolicies.ASK_EACH + " 下 " + level + " 必须确认");
        }
    }

    @Test
    @DisplayName("只读自动：只读放行，变更与高危仍需确认")
    void 只读自动只放行只读() {
        assertFalse(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.READ));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.CHANGE));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.DANGEROUS));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.BLOCKED));
    }

    @Test
    @DisplayName("只读自动：无法判级的命令按需要确认处理（不当作只读放行）")
    void 只读自动下未知等级仍需确认() {
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, null));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, ""));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, "unknown-level"));
    }

    @Test
    @DisplayName("统一允许：除禁止类外不再询问")
    void 统一允许除禁止外全部放行() {
        assertFalse(RemotePolicies.requiresAsk(RemotePolicies.ALLOW_ALL, RemoteRisk.READ));
        assertFalse(RemotePolicies.requiresAsk(RemotePolicies.ALLOW_ALL, RemoteRisk.CHANGE));
        assertFalse(RemotePolicies.requiresAsk(RemotePolicies.ALLOW_ALL, RemoteRisk.DANGEROUS));
    }

    @Test
    @DisplayName("禁止类命令在任何策略下都必须确认（不得静默失败）")
    void 禁止类任何策略下都需确认() {
        for (String policy : RemotePolicies.ORDERED_VALUES) {
            assertTrue(RemotePolicies.requiresAsk(policy, RemoteRisk.BLOCKED), "策略 " + policy + " 下禁止类命令仍需让用户看到并决定");
        }
    }

    @Test
    @DisplayName("未知策略在门控判断上等价于逐条确认（fail-closed）")
    void 未知策略等价于逐条确认() {
        assertTrue(RemotePolicies.requiresAsk(null, RemoteRisk.READ));
        assertTrue(RemotePolicies.requiresAsk("", RemoteRisk.READ));
        assertTrue(RemotePolicies.requiresAsk("随便写的值", RemoteRisk.READ));
    }

    @Test
    @DisplayName("按真实命令文本判级后套用策略")
    void 真实命令文本按只读自动放行只读命令() {
        String readCommand = "uname -a && df -h";
        String changeCommand = "systemctl restart nginx";
        String dangerousCommand = "reboot";

        assertEquals(RemoteRisk.READ, RemoteRisk.levelOf(readCommand));
        assertEquals(RemoteRisk.CHANGE, RemoteRisk.levelOf(changeCommand));
        assertEquals(RemoteRisk.DANGEROUS, RemoteRisk.levelOf(dangerousCommand));

        assertFalse(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.levelOf(readCommand)));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.levelOf(changeCommand)));
        assertTrue(RemotePolicies.requiresAsk(RemotePolicies.AUTO_READ, RemoteRisk.levelOf(dangerousCommand)));
    }

    @Test
    @DisplayName("skipsAnyApproval 只在非逐条确认时为真")
    void 是否跳过审批() {
        assertFalse(RemotePolicies.skipsAnyApproval(RemotePolicies.ASK_EACH));
        assertFalse(RemotePolicies.skipsAnyApproval("脏数据"));
        assertTrue(RemotePolicies.skipsAnyApproval(RemotePolicies.AUTO_READ));
        assertTrue(RemotePolicies.skipsAnyApproval(RemotePolicies.ALLOW_ALL));
    }
}
