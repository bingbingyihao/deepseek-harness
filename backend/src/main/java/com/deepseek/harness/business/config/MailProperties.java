package com.deepseek.harness.business.config;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 邮件配置（application.yml 中 {@code harness.mail.*}）。
 *
 * <h2>用途</h2>
 *
 * <p>目前只有一个场景：<b>初始化管理员账号时，把随机生成的用户名与口令发到邮箱</b>。
 * 在此之前凭据是打到启动日志里的（见 {@code SysUserSeeder}），
 * 而桌面端/容器部署的日志普通用户既找不到、也不会看，
 * 于是「账号建好了但拿不到」成了常事。改用邮件投递后，
 * 部署方只要能在邮箱里看到这封信就能登录。
 *
 * <h2>为什么单独建这个类，而不是塞进 HarnessProperties</h2>
 *
 * <p>{@link HarnessProperties} 是「本机高权限 API 的暴露面收敛」配置，
 * 语义上跟发信无关；混在一起会让那一大坨本机安全开关更难读。
 * 这里用独立的 {@code harness.mail} 前缀，也便于整体关掉邮件能力。
 *
 * <h2>默认值刻意留空</h2>
 *
 * <p>{@code host/username/password} 全部默认空 = 未配置 = 不启用邮件，
 * 此时行为退回「只记一条 WARN 日志」，不会因为少配一个字段就让启动失败。
 * 邮件是辅助通道，不能成为核心启动流程的硬依赖。
 */
@Data
@Component
@ConfigurationProperties(prefix = "harness.mail")
public class MailProperties {

    /**
     * SMTP 服务器地址，如 QQ 邮箱为 {@code smtp.qq.com}。
     *
     * <p>留空表示<b>不启用邮件</b>。
     */
    private String host = "";

    /** SMTP 端口。QQ 邮箱：SSL 用 465，STARTTLS 用 587。 */
    private int port = 465;

    /**
     * 发件邮箱账号（同时作为 SMTP 登录名）。
     *
     * <p>注意：QQ 邮箱这里填<b>完整邮箱地址</b>（如 {@code 1234567@qq.com}），
     * 不是昵称。
     */
    private String username = "";

    /**
     * SMTP 授权码。
     *
     * <p><b>不是邮箱登录密码</b>：QQ 邮箱需在「设置 → 账户 → POP3/SMTP 服务」里
     * 开启服务后单独生成一串授权码。用登录密码做 SMTP 认证会被服务端拒绝。
     *
     * <p>该值属于敏感信息，生产环境应通过环境变量 {@code HARNESS_MAIL_PASSWORD} 注入，
     * 不要提交到代码库。
     */
    private String password = "";

    /**
     * 是否启用 SSL（隐式 TLS）。
     *
     * <p>QQ 邮箱 465 端口必须为 true；若你用 587 端口走 STARTTLS，
     * 则把这里设为 false 并自行确认 {@code starttls.enable} 生效（默认会按端口推断）。
     */
    private boolean sslEnabled = true;

    /** 发件人显示地址；留空则回落到 {@link #username}。 */
    private String from = "";

    /** 发件人显示名称。 */
    private String fromName = "DeepSeek Harness";

    /**
     * 登录入口地址，写进凭据邮件里，方便收到信后直接点开。
     *
     * <p>留空则邮件里不写入口。刻意<b>不</b>默认成 {@code http://localhost:8080}：
     * 部署在服务器上时，猜一个错地址比不给地址更容易误导人。
     */
    private String loginUrl = "";

    /**
     * 收件人列表。
     *
     * <p>支持多个（初始化凭据同时发给运维与负责人）。留空 = 不启用邮件——
     * 因为没有收件人的邮件发出去毫无意义，只会白白消耗发信额度。
     */
    private List<String> to = new ArrayList<>();

    /**
     * 单次发送的超时时间（毫秒）。
     *
     * <p>必须有上限：建号是在启动流程里同步做的，SMTP 卡住会让整个应用迟迟起不来。
     * 超时后按发送失败处理（记 WARN、继续启动），绝不阻塞启动。
     */
    private int timeoutMs = 10_000;

    /**
     * 是否真的发送。
     *
     * <p>单独留一个开关（而不是只看配置是否齐全），是为了让「本地调试时不想真发信」
     * 和「配置齐全但临时停发」这两种情况都能表达出来。
     */
    private boolean enabled = true;

    /**
     * 配置是否完整到「可以发信」。
     *
     * <p>四个条件缺一不可：总开关打开、有 SMTP 地址、有登录名与授权码、至少一个收件人。
     * 判定集中在这里，避免调用方各写一份（漏判一项就会在真正发送时抛异常）。
     */
    public boolean isReady() {
        return enabled
                && host != null
                && !host.isBlank()
                && username != null
                && !username.isBlank()
                && password != null
                && !password.isBlank()
                && !effectiveRecipients().isEmpty();
    }

    /**
     * 实际生效的收件人（已去掉空白项）。
     *
     * <p><b>为什么不能直接判断 {@code to.isEmpty()}</b>：yml 里写的是
     * {@code to: ${HARNESS_MAIL_TO:}}，未配置时绑定结果是「含一个空串的列表」而不是空列表。
     * 直接用 isEmpty 判定会认为「配置好了」，然后在发送时抛 AddressException。
     * 所有接受收件人的地方都走这里，不要直接读 {@link #to}。
     */
    public List<String> effectiveRecipients() {
        List<String> result = new ArrayList<>();
        if (to == null) {
            return result;
        }
        for (String addr : to) {
            if (addr == null) {
                continue;
            }
            // 支持一个元素里写多个地址（逗号分隔），便于用单个环境变量注入
            for (String part : addr.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    /** 实际生效的发件地址：优先 {@link #from}，未配则用 SMTP 登录名。 */
    public String effectiveFrom() {
        return (from == null || from.isBlank()) ? username : from;
    }

    /**
     * 用于日志的脱敏描述，如 {@code smtp.qq.com:465 → [a***@qq.com]}。
     *
     * <p>凭据绝不出现在日志里：授权码泄露等于邮箱被接管，
     * 而它恰好是「配置对不对」排查时最容易被顺手打印出来的东西。
     */
    public String describeForLog() {
        return host + ":" + port + " → " + maskRecipients();
    }

    /** 收件人脱敏：只保留首字符与域名，如 {@code a***@qq.com}。 */
    public String maskRecipients() {
        List<String> addrs = effectiveRecipients();
        if (addrs.isEmpty()) {
            return "[]";
        }
        List<String> masked = new ArrayList<>(addrs.size());
        for (String addr : addrs) {
            masked.add(mask(addr));
        }
        return masked.toString();
    }

    /** 单个邮箱地址脱敏：{@code 12345678@qq.com → 1***@qq.com}。 */
    static String mask(String addr) {
        if (addr == null || addr.isBlank()) {
            return "***";
        }
        int at = addr.indexOf('@');
        if (at <= 0) {
            // 没有 @ 或 @ 在最前面：无法判断结构，整串打码，宁可信息少也不泄露
            return "***";
        }
        return addr.charAt(0) + "***" + addr.substring(at);
    }
}
