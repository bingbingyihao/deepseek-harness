package com.deepseek.harness.business.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * 校验 {@code application.yml} 里的 {@code harness.mail.*} 能正确绑定到 {@link MailProperties}。
 *
 * <p><b>为什么要专门测这个</b>：yml 里收件人写的是 {@code ${HARNESS_MAIL_TO:}} 这种
 * 「逗号分隔字符串 → List」的写法。Spring 对 String→List 的绑定行为与直觉不同：
 * 不配时得到的是「含一个空串的列表」，多地址时按逗号展开。如果只靠跑应用来发现，
 * 表现会是「启动说发了、邮箱没收到」这种无从排查的现象。
 *
 * <p>本文件使用 example.com 等纯示例地址，不含任何真实邮箱。
 *
 * <p>这里不启动 Spring 容器，只用 {@link Binder} 直接绑定 map —— 快、且不依赖外部服务。
 */
class MailPropertiesBindingTest {

    private MailProperties bind(String to) {
        MapConfigurationPropertySource src = new MapConfigurationPropertySource();
        src.put("harness.mail.host", "smtp.example.com");
        src.put("harness.mail.port", "465");
        src.put("harness.mail.username", "sender@example.com");
        src.put("harness.mail.password", "dummy-auth-code");
        src.put("harness.mail.ssl-enabled", "true");
        src.put("harness.mail.enabled", "true");
        if (to != null) {
            src.put("harness.mail.to", to);
        }
        return new Binder(src).bind("harness.mail", MailProperties.class).get();
    }

    @Test
    void 单个收件人绑定正确() {
        MailProperties p = bind("receiver@example.com");
        assertEquals(List.of("receiver@example.com"), p.effectiveRecipients());
        assertTrue(p.isReady());
    }

    @Test
    void 逗号分隔的多个收件人绑定正确() {
        MailProperties p = bind("a@example.com,b@example.com");
        assertEquals(List.of("a@example.com", "b@example.com"), p.effectiveRecipients());
        assertTrue(p.isReady());
    }

    /**
     * 空占位符（{@code ${HARNESS_MAIL_TO:}} 未设置环境变量时的真实形态）必须判为不可用。
     *
     * <p>这是本类最关键的一条：若这里判定失误，运行期会在发送时抛 AddressException。
     */
    @Test
    void 空收件人不算配置完成() {
        MailProperties p = bind("");
        assertFalse(p.isReady(), "空收件人不应算配置完成");
        assertTrue(p.effectiveRecipients().isEmpty());
    }

    @Test
    void 未配置收件人不算配置完成() {
        MailProperties p = bind(null);
        assertFalse(p.isReady());
    }
}
