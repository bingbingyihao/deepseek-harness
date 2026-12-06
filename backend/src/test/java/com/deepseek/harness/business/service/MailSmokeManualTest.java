package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.MailProperties;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 手动触发的真实 SMTP 连通性验证（默认跳过）。
 *
 * <p>为什么需要它：单元测试把发信服务 mock 掉了，只能证明「调用发生了」，
 * 证明不了「SMTP 地址/端口/授权码真的能发出信」——后者才是配置最容易出错的地方
 * （授权码当成登录密码、端口写成 25、SSL 没开）。
 *
 * <p><b>本文件不含任何真实凭据</b>：SMTP 账号、授权码与收件人全部从环境变量读取，
 * 这样它才能安全地提交进代码库。执行方式：
 *
 * <pre>
 * 设置环境变量（PowerShell 示例，仅当前会话生效）：
 *   $env:HARNESS_MAIL_USERNAME="你的发件邮箱"
 *   $env:HARNESS_MAIL_PASSWORD="你的SMTP授权码"
 *   $env:HARNESS_MAIL_TO="收件邮箱"
 * 然后运行：
 *   mvn test -Dtest=MailSmokeManualTest -Dmail.smoke.enabled=true
 * </pre>
 *
 * <p>未设置环境变量时该用例直接跳过（返回），不会失败、也不会发出任何邮件。
 */
class MailSmokeManualTest {

    @Test
    void 真实发送一封凭据邮件() {
        if (!Boolean.getBoolean("mail.smoke.enabled")) {
            return; // 默认不跑：CI 无网络，且不该每次构建都发信
        }
        String username = System.getenv("HARNESS_MAIL_USERNAME");
        String password = System.getenv("HARNESS_MAIL_PASSWORD");
        String to = System.getenv("HARNESS_MAIL_TO");
        if (isBlank(username) || isBlank(password) || isBlank(to)) {
            System.out.println("未设置 HARNESS_MAIL_USERNAME / HARNESS_MAIL_PASSWORD / HARNESS_MAIL_TO，跳过真实发信");
            return;
        }

        MailProperties p = new MailProperties();
        p.setHost("smtp.qq.com");
        p.setPort(465);
        p.setUsername(username);
        p.setPassword(password);
        List<String> recipients = new ArrayList<>();
        for (String addr : to.split(",")) {
            if (!addr.trim().isEmpty()) {
                recipients.add(addr.trim());
            }
        }
        p.setTo(recipients);
        p.setLoginUrl("http://127.0.0.1:8080");

        MailService service = new MailService(p);
        boolean ok = service.sendAdminCredentials("adm-smoketest", "TestPass12345678", p.getLoginUrl());
        System.out.println("真实发信结果 = " + ok + "，收件人 = " + p.maskRecipients());
        Assertions.assertTrue(ok, "真实 SMTP 发送失败，请检查授权码/端口/SSL 配置");
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
