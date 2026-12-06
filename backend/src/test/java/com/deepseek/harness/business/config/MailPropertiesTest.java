package com.deepseek.harness.business.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 邮件配置的判定与脱敏测试。
 *
 * <p><b>最需要钉住的是「未配置时不要误判成已配置」</b>：
 * yml 里写的是 {@code to: ${HARNESS_MAIL_TO:}}，未设置环境变量时 Spring 绑定出来的
 * 是「含一个空串的列表」而不是空列表。若 {@code isReady()} 直接看 {@code !to.isEmpty()}，
 * 就会认为配置齐备，然后在真正发送时抛 AddressException —— 表象是
 * 「启动日志说发了，邮箱里什么都没有」。
 */
class MailPropertiesTest {

    /** 造一份「四项齐全」的配置，便于各用例在此基础上改一项。 */
    private MailProperties readyProperties() {
        MailProperties p = new MailProperties();
        p.setHost("smtp.qq.com");
        p.setPort(465);
        p.setUsername("sender@qq.com");
        p.setPassword("authcode");
        p.setTo(new ArrayList<>(List.of("receiver@qq.com")));
        return p;
    }

    @Test
    void 配置齐全时可用() {
        assertTrue(readyProperties().isReady());
    }

    /** 空串收件人列表（yml 占位符未配置时的真实形态）必须判为不可用。 */
    @Test
    void 收件人为空串时不可用() {
        MailProperties p = readyProperties();
        p.setTo(new ArrayList<>(Arrays.asList("")));
        assertFalse(p.isReady(), "含空串的收件人列表不应算配置完成");
        assertTrue(p.effectiveRecipients().isEmpty());
    }

    @Test
    void 空收件人列表时不可用() {
        MailProperties p = readyProperties();
        p.setTo(new ArrayList<>());
        assertFalse(p.isReady());
    }

    @Test
    void null收件人时不可用() {
        MailProperties p = readyProperties();
        p.setTo(null);
        assertFalse(p.isReady(), "收件人为 null 不应抛异常，而应判为不可用");
    }

    @Test
    void 缺域名或授权码时不可用() {
        MailProperties noHost = readyProperties();
        noHost.setHost("");
        assertFalse(noHost.isReady());

        MailProperties noUser = readyProperties();
        noUser.setUsername(" ");
        assertFalse(noUser.isReady(), "空白用户名也应视为未配置");

        MailProperties noPwd = readyProperties();
        noPwd.setPassword("");
        assertFalse(noPwd.isReady(), "没授权码无法认证，应视为未配置");
    }

    /** 总开关关掉时，即使配置齐全也不发信。 */
    @Test
    void 开关关闭时不可用() {
        MailProperties p = readyProperties();
        p.setEnabled(false);
        assertFalse(p.isReady());
    }

    /** 单个收件人里用逗号写多个地址（便于用一个环境变量注入多个收件人）。 */
    @Test
    void 逗号分隔的收件人被展开() {
        MailProperties p = readyProperties();
        p.setTo(new ArrayList<>(List.of("a@qq.com, b@qq.com", "c@qq.com")));
        assertEquals(List.of("a@qq.com", "b@qq.com", "c@qq.com"), p.effectiveRecipients());
    }

    @Test
    void 发件地址留空时回落到登录名() {
        MailProperties p = readyProperties();
        assertEquals("sender@qq.com", p.effectiveFrom());
        p.setFrom("noreply@qq.com");
        assertEquals("noreply@qq.com", p.effectiveFrom());
    }

    /**
     * 日志里绝不能出现完整收件地址与授权码。
     *
     * <p>这类「配置对不对」的排查日志最容易被顺手写成
     * {@code log.info("mail config: {}", properties)} —— 那等于把授权码打进日志。
     */
    @Test
    void 收件人脱敏() {
        MailProperties p = readyProperties();
        assertEquals("[r***@qq.com]", p.maskRecipients());
        assertFalse(p.maskRecipients().contains("receiver"), "日志不应包含完整收件地址");
        // describeForLog 只带主机端口与脱敏后地址，天然不含授权码
        assertFalse(p.describeForLog().contains("authcode"), "日志描述不应包含授权码");
    }

    @Test
    void 异常地址打码为星号() {
        assertEquals("***", MailProperties.mask(null));
        assertEquals("***", MailProperties.mask(""));
        assertEquals("***", MailProperties.mask("no-at-sign"), "无 @ 的串应整串打码");
        assertEquals("***", MailProperties.mask("@qq.com"), "@ 在最前面时应整串打码");
    }

    /** 默认值必须「不可用」：没配置就不该发信，也不该让启动失败。 */
    @Test
    void 默认配置不可用() {
        assertFalse(new MailProperties().isReady());
    }
}
