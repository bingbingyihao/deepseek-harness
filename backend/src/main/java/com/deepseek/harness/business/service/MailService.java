package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.MailProperties;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

/**
 * 邮件发送服务。
 *
 * <h2>目前只有一件事：把初始管理员的账号与口令发给部署方</h2>
 *
 * <p>为什么用邮件而不是继续打日志：随机生成的凭据只在启动日志里出现一次，
 * 而桌面端把日志写进 {@code %APPDATA%\deepseek-harness\logs\backend.log}、
 * 容器部署在 {@code docker logs} 里——两者都不是普通用户会去看的地方。
 * 「账号建好了却拿不到」在实践中比「凭据写进日志」的风险更常见。
 *
 * <h2>三条硬约束</h2>
 *
 * <ol>
 *   <li><b>绝不因为发信失败而影响启动</b>：SMTP 不可达、授权码过期、被反垃圾拦截……
 *       这些都不该让一个能正常跑的应用起不来。所有异常在此吞掉并记 WARN；
 *   <li><b>绝不把授权码写进日志</b>：日志里只出现脱敏后的收发件地址；
 *   <li><b>必须设超时</b>：建号发生在启动流程里，SMTP 卡住会让启动一起卡住。
 * </ol>
 *
 * <h2>为什么自己构造 JavaMailSenderImpl，而不是用 Spring 的 {@code spring.mail.*} 自动装配</h2>
 *
 * <p>自动装配要求把配置放在 {@code spring.mail.*} 下，而本项目的业务配置统一收在
 * {@code harness.*} 里（见 {@code HarnessProperties}）。两个来源会让「到底哪个生效」
 * 变成需要翻文档才能回答的问题。这里按 {@link MailProperties} 现场构造，
 * 单一来源、也便于在未配置时完全不创建任何 bean。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MailService {

    private final MailProperties properties;

    /**
     * 发送初始管理员的账号与口令。
     *
     * <p><b>不抛异常</b>：返回 {@code false} 表示没发出去（未配置或发送失败），
     * 调用方据此决定是否补一条日志兜底，但绝不能因此中断建号流程。
     *
     * @param username 随机生成的登录名
     * @param password 随机生成的明文口令（仅此刻存在，函数返回后即不可再取）
     * @param loginUrl 登录入口地址；为空时邮件里不写入口，只写账号口令
     * @return 是否成功投递给 SMTP 服务器
     */
    public boolean sendAdminCredentials(String username, String password, String loginUrl) {
        if (!properties.isReady()) {
            // 未配置不是错误：默认部署就不配邮件，此时静默跳过。
            // 但要留一条 INFO，否则「为什么没收到邮件」无从排查。
            log.info("邮件未启用或配置不完整，跳过发送初始管理员凭据（见 harness.mail.*）");
            return false;
        }
        try {
            JavaMailSenderImpl sender = buildSender();
            MimeMessage message = sender.createMimeMessage();
            // multipart=false：纯文本即可，HTML 邮件更容易被当成垃圾邮件
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(properties.effectiveFrom(), properties.getFromName());
            helper.setTo(properties.effectiveRecipients().toArray(new String[0]));
            helper.setSubject("【DeepSeek Harness】初始管理员账号已创建");
            helper.setText(buildBody(username, password, loginUrl), false);
            sender.send(message);
            log.info("初始管理员凭据已发送至 {}", properties.maskRecipients());
            return true;
        } catch (MessagingException | RuntimeException | java.io.UnsupportedEncodingException e) {
            // 只记异常摘要，不记完整堆栈里可能夹带的凭据：
            // 但 message 里也可能出现收件地址，故统一走脱敏描述。
            log.warn("初始管理员凭据邮件发送失败（{}）：{}。账号已创建成功，可直连数据库查看或重置口令。", properties.describeForLog(), e.getMessage());
            return false;
        }
    }

    /** 发一封测试邮件，用于运维自查 SMTP 配置是否正确。 */
    public boolean sendTestMail() {
        if (!properties.isReady()) {
            return false;
        }
        try {
            JavaMailSenderImpl sender = buildSender();
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(properties.effectiveFrom(), properties.getFromName());
            helper.setTo(properties.effectiveRecipients().toArray(new String[0]));
            helper.setSubject("【DeepSeek Harness】邮件配置自检");
            helper.setText("这是一封测试邮件：能收到说明 harness.mail.* 配置正确。", false);
            sender.send(message);
            return true;
        } catch (MessagingException | RuntimeException | java.io.UnsupportedEncodingException e) {
            log.warn("测试邮件发送失败（{}）：{}", properties.describeForLog(), e.getMessage());
            return false;
        }
    }

    /**
     * 按配置构造发信器。
     *
     * <p>每次发送现构造一个而不是做成单例 bean：发信是极低频操作（一生一次），
     * 没必要为它维护连接池；反过来，做成 bean 就得处理「配置未填时 bean 是否该存在」的
     * 条件装配问题，反而更绕。
     */
    private JavaMailSenderImpl buildSender() {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(properties.getHost());
        sender.setPort(properties.getPort());
        sender.setUsername(properties.getUsername());
        sender.setPassword(properties.getPassword());
        sender.setDefaultEncoding("UTF-8");

        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.ssl.enable", String.valueOf(properties.isSslEnabled()));
        // 三个超时都必须显式设置：默认值是「无限等待」，
        // 一旦 SMTP 地址不可达，启动就会被拖死在这里。
        int timeout = properties.getTimeoutMs() > 0 ? properties.getTimeoutMs() : 10_000;
        props.put("mail.smtp.connectiontimeout", String.valueOf(timeout));
        props.put("mail.smtp.timeout", String.valueOf(timeout));
        props.put("mail.smtp.writetimeout", String.valueOf(timeout));
        return sender;
    }

    /**
     * 邮件正文（纯文本）。
     *
     * <p>刻意写得像一封「操作通知」而不是系统告警：口令明文出现在邮件里，
     * 所以正文必须明确要求用户首次登录后立即修改，并提醒这封信应当删除。
     */
    private String buildBody(String username, String password, String loginUrl) {
        StringBuilder sb = new StringBuilder();
        sb.append("系统检测到当前数据库中还没有管理员账号，已自动创建初始管理员。\n\n");
        sb.append("登录名：").append(username).append('\n');
        sb.append("口  令：").append(password).append('\n');
        if (loginUrl != null && !loginUrl.isBlank()) {
            sb.append("登录地址：").append(loginUrl).append('\n');
        }
        sb.append('\n');
        sb.append("请注意：\n");
        sb.append("1. 这封邮件包含明文口令，请勿转发或截图外发，登录后请立即删除；\n");
        sb.append("2. 首次登录后请在「用户管理」中改成自己记得的用户名与口令；\n");
        sb.append("3. 该账号只在「系统中一个管理员都没有」时创建一次，重启不会重新生成或重置；\n");
        sb.append("4. 若口令遗失，只能直连数据库修改（参见 docs/auth-and-admin.md）。\n");
        return sb.toString();
    }
}
