package com.deepseek.harness.business.tool;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 代码安全检查（{@code security_scan}）使用的规则集。
 *
 * <p>为什么用「固定规则」而不是让模型自己 grep：安全检查需要**确定性**与**可复现**——
 * 同一份代码每次扫描都应得到同样的结论，且不能因为模型当时「没想到」而漏掉某类问题。
 * 规则只负责把可疑点定位到「文件:行号 + 规则 + 建议」，是否真的是漏洞、要不要修，
 * 仍由模型结合上下文判断（工具输出会明确提示这一点，避免把规则命中当成定论）。
 *
 * <p>规则按严重级别分三档：{@link Severity#HIGH} 一般需要修、{@link Severity#MEDIUM} 需结合上下文确认、
 * {@link Severity#LOW} 建议关注（默认不展示，可用工具参数打开）。
 *
 * <p>噪音控制：正则里对「明显的占位符」（如 {@code ${DB_PASSWORD}}、{@code changeme}）做了负向排除；
 * 文档类文件（README/*.md/*.txt 等）由扫描端统一跳过，避免把示例代码当成真实漏洞。
 */
final class SecurityRules {

    /** 严重级别。 */
    enum Severity {
        HIGH("high", "高危"),
        MEDIUM("medium", "中危"),
        LOW("low", "低危");

        private final String code;
        private final String label;

        Severity(String code, String label) {
            this.code = code;
            this.label = label;
        }

        /** 稳定的小写代号（工具参数与输出中使用）。 */
        String code() {
            return code;
        }

        /** 中文展示名。 */
        String label() {
            return label;
        }

        /** 解析级别代号（大小写不敏感）；无法识别时返回默认值。 */
        static Severity parse(String value, Severity fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (Severity severity : values()) {
                if (severity.code.equals(normalized)) {
                    return severity;
                }
            }
            return fallback;
        }
    }

    /**
     * 一条检查规则。
     *
     * @param id 规则编号（如 SEC001），用于在报告中引用
     * @param category 问题类别（如「硬编码凭据」「注入」）
     * @param severity 严重级别
     * @param message 命中的问题描述
     * @param suggestion 修复建议
     * @param pattern 行内匹配正则
     * @param exts 适用的文件扩展名（不含点，小写）；{@code null} 表示适用于全部代码/配置文件
     */
    record Rule(
            String id,
            String category,
            Severity severity,
            String message,
            String suggestion,
            Pattern pattern,
            Set<String> exts) {

        /** 该规则是否适用于此扩展名（{@code null} 扩展名表示无扩展名文件，如 .env / Dockerfile）。 */
        boolean appliesTo(String ext) {
            return exts == null || exts.contains(ext == null ? "" : ext);
        }
    }

    /** 扫描端统一跳过的文档类扩展名：这些文件里的「示例密钥」通常是说明文字而非真实漏洞。 */
    static final Set<String> DOC_EXTS = Set.of("md", "markdown", "txt", "rst", "adoc", "log", "lock", "svg");

    // ---- 语言/文件分组（供规则声明适用范围） ----

    private static final Set<String> JVM = Set.of("java", "kt", "kts", "scala", "groovy");
    private static final Set<String> WEB = Set.of("js", "jsx", "ts", "tsx", "vue", "mjs", "cjs", "html", "htm");
    private static final Set<String> PY = Set.of("py");
    private static final Set<String> GO = Set.of("go");
    private static final Set<String> SQL = Set.of("sql");
    private static final Set<String> CONF = Set.of(
            "yml",
            "yaml",
            "properties",
            "ini",
            "cfg",
            "conf",
            "toml",
            "xml",
            "json",
            "env",
            "gradle",
            "tf",
            "tfvars",
            "sh",
            "bash",
            "ps1",
            "bat",
            "cmd",
            "");
    private static final Set<String> CODE = Set.of(
            "java", "kt", "kts", "scala", "groovy", "js", "jsx", "ts", "tsx", "vue", "mjs", "cjs", "html", "htm", "py",
            "rb", "go", "php", "cs", "c", "cc", "cpp", "h", "hpp", "swift", "rs", "sql", "sh", "bash", "ps1");

    /** 规则总表（顺序即报告内的展示顺序）。 */
    static final List<Rule> RULES = List.of(
            // ---------- HIGH：通常需要修复 ----------
            rule(
                    "SEC001",
                    "硬编码凭据",
                    Severity.HIGH,
                    "疑似硬编码口令/密钥（值直接写在代码或配置里）",
                    "改为从环境变量或密钥管理服务读取（如 ${DB_PASSWORD} / System.getenv），并轮换已泄漏的值",
                    null,
                    "(?i)\\b(password|passwd|pwd|secret|api[_-]?key|apikey|access[_-]?key|secret[_-]?key"
                            + "|auth[_-]?token|private[_-]?key|client[_-]?secret)\\b\\s*[:=]\\s*[\"']?"
                            + "(?![\\s\"'<${*\\[]|xxx|your|change|example|placeholder|sample|fake|dummy|redacted|none|null)"
                            + "[A-Za-z0-9_\\-+/=.]{6,}[\"']?"),
            rule(
                    "SEC002",
                    "硬编码凭据",
                    Severity.HIGH,
                    "疑似云厂商 AccessKey / 大模型 API Key 明文",
                    "立即作废该密钥并改用环境变量注入；已提交到 git 历史的还需清理历史",
                    null,
                    "\\b(AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{20,}|xox[baprs]-[A-Za-z0-9-]{10,})\\b"),
            rule(
                    "SEC003",
                    "注入",
                    Severity.HIGH,
                    "SQL 语句疑似由字符串拼接而成（SQL 注入风险）",
                    "改用参数化查询 / 预编译语句（PreparedStatement、MyBatis #{}、? 占位符）",
                    Set.of("java", "kt", "js", "jsx", "ts", "tsx", "py", "go", "php", "cs", "rb", "sql"),
                    // 第二段要求「拼接变量」出现在 SQL 语境中
                    // 而不是「只要出现 + id / + name 就算注入」：后者会把
                    // `throw new BizException(404, "记录不存在: " + id)` 这类中文业务异常消息
                    // 全部误报成 SQL 注入，噪音大到让真实问题被淹没。
                    "(?i)([\"']\\s*(select|insert|update|delete|replace)\\b[^\"';]{0,200}[\"']\\s*\\+)"
                            + "|((?i:select|where|insert\\s+into|update|delete\\s+from|order\\s+by|group\\s+by|limit)"
                            + "\\s[^\\n]{0,120}\\+\\s*\\w)"
                            + "|(?i)(f[\"']\\s*(select|insert|update|delete)\\b[^\"']*\\{)"),
            rule(
                    "SEC004",
                    "命令注入",
                    Severity.HIGH,
                    "疑似把动态内容拼进系统命令执行（命令注入风险）",
                    "改用参数数组形式（ProcessBuilder 列表参 / exec([\"cmd\", arg])），不要经过 shell 拼接；" + "并对输入做白名单校验",
                    CODE,
                    "(Runtime\\.getRuntime\\(\\)\\.exec\\s*\\([^)]*\\+)"
                            + "|(ProcessBuilder\\s*\\([^)]*\\+)|(os\\.system\\s*\\()|(subprocess\\.[a-z]+\\s*\\([^)]*shell\\s*=\\s*True)"
                            + "|(child_process\\.(exec|execSync)\\s*\\()|(exec\\.Command\\s*\\()"),
            rule(
                    "SEC005",
                    "不安全反序列化",
                    Severity.HIGH,
                    "使用了不安全的反序列化入口（可能被构造的字节流触发 RCE）",
                    "改用 JSON 等数据格式；必须反序列化时启用类型白名单/ObjectInputFilter，Python 用 yaml.safe_load",
                    Set.of("java", "kt", "py", "rb", "php", "cs"),
                    "(new\\s+ObjectInputStream)|(\\.readObject\\s*\\()|(pickle\\.loads?\\s*\\()|(yaml\\.load\\s*\\()"
                            + "|(Marshal\\.load)|(unserialize\\s*\\()"),
            rule(
                    "SEC006",
                    "传输安全",
                    Severity.HIGH,
                    "疑似关闭了 TLS/证书校验（使 HTTPS 形同虚设，易被中间人攻击）",
                    "恢复证书校验；自签名场景应把证书导入信任库，而不是全局信任所有证书",
                    null,
                    "(?i)(trust[_-]?all|allowallhostnameverifier|insecureskipverify\\s*[:=]\\s*true|verify\\s*=\\s*False"
                            + "|rejectunauthorized\\s*:\\s*false|checkServerTrusted\\s*\\([^)]*\\)\\s*\\{\\s*\\})"),

            // ---------- MEDIUM：需结合上下文确认 ----------
            rule(
                    "SEC007",
                    "弱加密",
                    Severity.MEDIUM,
                    "使用了 MD5/SHA1 等已不安全的摘要算法",
                    "口令存储改用 bcrypt/argon2/PBKDF2；仅做完整性校验可用 SHA-256",
                    CODE,
                    "(?i)(messagedigest\\.getinstance\\s*\\(\\s*[\"'](md5|sha-?1)[\"'])|(hashlib\\.(md5|sha1)\\s*\\()"
                            + "|(cryptography\\.|createHash\\s*\\(\\s*[\"'](md5|sha1)[\"'])|(new\\s+md5)"),
            rule(
                    "SEC008",
                    "前端安全",
                    Severity.MEDIUM,
                    "疑似将不可信内容写入 HTML（XSS 汇聚点）",
                    "优先用 textContent / 转义后再渲染；必须渲染 HTML 时先经 DOMPurify 等净化库",
                    WEB,
                    "((innerHTML|outerHTML)\\s*[+\\-]?=)|(dangerouslySetInnerHTML)|(v-html\\s*=)|(document\\.write\\s*\\()"
                            + "|(insertAdjacentHTML\\s*\\()"),
            rule(
                    "SEC009",
                    "路径穿越",
                    Severity.MEDIUM,
                    "疑似用外部输入直接拼接文件路径（目录穿越风险）",
                    "拼接后用规范化路径校验是否仍在允许的根目录内（如 Path.normalize + startsWith），并拒绝 .. 片段",
                    CODE,
                    "(?i)((new\\s+File|Paths\\.get|Path\\.of|Files\\.(read|write)|open|readFile|writeFile)\\s*\\([^)]*\\+)"
                            + "|(\\.\\./\\.\\.)"),
            rule(
                    "SEC010",
                    "动态执行",
                    Severity.MEDIUM,
                    "使用了动态代码执行能力（eval/exec/Function），易被注入利用",
                    "改用显式分支或映射表；确需执行时严格限制输入来源",
                    Set.of("js", "jsx", "ts", "tsx", "vue", "py", "php", "rb"),
                    "((?<![\\w.])eval\\s*\\()|((?<![\\w.])exec\\s*\\()|(new\\s+Function\\s*\\()|(setTimeout\\s*\\(\\s*[\"'])"),
            rule(
                    "SEC011",
                    "访问控制",
                    Severity.MEDIUM,
                    "疑似放开了鉴权/关闭了 CSRF 防护",
                    "确认该接口确实需要匿名访问；生产环境应保持 CSRF 与鉴权开启，并用白名单而非通配",
                    CODE,
                    "(?i)(permitall\\s*\\(\\s*\\))|(@permitall)|(csrf\\s*\\(\\s*\\)\\s*\\.\\s*disable)|(csrf\\(\\)\\.disable)"
                            + "|(authorizeRequests\\s*\\(\\s*\\)\\s*\\.\\s*anyRequest\\s*\\(\\s*\\)\\s*\\.\\s*permitAll)"
                            + "|(@csrf_exempt)|(auth:?\\s*false)"),
            rule(
                    "SEC012",
                    "跨域配置",
                    Severity.MEDIUM,
                    "CORS 允许任意来源（配合凭据时风险更高）",
                    "改为精确来源白名单；确需通配时不要同时允许携带凭据（allowCredentials）",
                    CODE,
                    "(?i)(allowedorigins?\\s*\\(\\s*[\"']\\*[\"'])|(allowedoriginpatterns?\\s*\\(\\s*[\"']\\*[\"'])"
                            + "|(access-control-allow-origin[\"']?\\s*[:,]\\s*[\"']\\*[\"'])|(cors\\s*\\(\\s*\\)\\s*;)"
                            + "|(allow_origins\\s*=\\s*\\[\\s*[\"']\\*[\"']\\s*\\])"),
            rule(
                    "SEC013",
                    "敏感信息泄漏",
                    Severity.MEDIUM,
                    "疑似把口令/令牌等敏感值写进日志",
                    "日志中只输出定位信息（用户 id、请求 id），不要输出凭据本身；必要时掩码显示",
                    CODE,
                    "(?i)(log\\.(trace|debug|info|warn|error)|logger\\.(debug|info|warning|error)|print|console\\.log)"
                            + "\\s*\\([^)]{0,120}(password|passwd|token|secret|api[_-]?key|credential)"),
            rule(
                    "SEC014",
                    "会话安全",
                    Severity.MEDIUM,
                    "疑似关闭了 JWT/签名校验或使用 alg=none",
                    "保持签名校验开启；显式限定允许的签名算法，不接受客户端指定的 alg",
                    CODE,
                    "(?i)(verify_signature\\s*[:=]\\s*false)|(verify\\s*[:=]\\s*false[^\\n]{0,40}(jwt|token))"
                            + "|(alg[\\\"']?\\s*[:=]\\s*[\\\"']none[\\\"'])|(jwt\\.decode\\s*\\([^)]*verify\\s*=\\s*false)"),
            rule(
                    "SEC015",
                    "安全配置",
                    Severity.MEDIUM,
                    "疑似开启了调试开关/暴露了调试端点",
                    "生产环境关闭 debug/verbose 与调试端点（如 /actuator、werkzeug debugger）",
                    Set.of("java", "kt", "py", "yml", "yaml", "properties", "js", "ts", "json", "env", ""),
                    "(?i)(debug\\s*[:=]\\s*true)|(verbose\\s*[:=]\\s*true)|(flask_debug\\s*[:=]\\s*true)"
                            + "|(management\\.endpoints\\.web\\.exposure)"),

            // ---------- LOW：建议关注 ----------
            rule(
                    "SEC016",
                    "注入",
                    Severity.LOW,
                    "出现了 SQL 恒真条件（常见的注入测试特征）",
                    "确认是测试用例而非真实拼接逻辑；真实拼接请改参数化查询",
                    Set.of("java", "kt", "js", "ts", "py", "sql", "php", "go"),
                    "(?i)(or\\s+1\\s*=\\s*1)|(or\\s+[\\\"']1[\\\"']\\s*=\\s*[\\\"']1[\\\"'])|(admin[\\\"']?\\s*--\\s*$)"),
            rule(
                    "SEC017",
                    "安全待办",
                    Severity.LOW,
                    "存在与安全相关的 TODO/FIXME（可能是尚未收敛的风险点）",
                    "确认该风险是否已修复；已修复则删除标记，未修复请排期处理",
                    CODE,
                    "(?i)(todo|fixme|hack|xxx)[^\\n]{0,80}(security|auth|authz|password|inject|xss|csrf|越权|鉴权|安全|权限)"),
            rule(
                    "SEC018",
                    "传输安全",
                    Severity.LOW,
                    "使用了明文 HTTP 外联地址",
                    "生产环境改用 HTTPS；内网回环地址（localhost/127.0.0.1）可忽略",
                    CODE,
                    "(?i)http://(?!localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1\\]|example\\.com|schemas\\.|www\\.w3\\.org)"
                            + "[a-z0-9.-]+"),
            rule(
                    "SEC019",
                    "弱随机",
                    Severity.LOW,
                    "疑似用非密码学随机数生成安全敏感值（token/盐/验证码）",
                    "改用安全随机源（SecureRandom / crypto.randomBytes / secrets 模块）",
                    Set.of("java", "kt", "js", "jsx", "ts", "tsx", "py", "php", "go"),
                    // 同一行内同时出现「弱随机调用」与「安全敏感词」才算命中（两者顺序不限）
                    "(?i)(?=.*(Math\\.random\\s*\\(|new\\s+Random\\s*\\(|random\\.random\\s*\\(|rand\\.intn))"
                            + "(?=.*(token|salt|secret|session|nonce|otp|verify|code))"),
            rule(
                    "SEC020",
                    "敏感信息泄漏",
                    Severity.LOW,
                    "出现了与「跳过校验/临时放行」相关的注释标记",
                    "确认是否遗留了临时绕过逻辑，收敛后删除",
                    CODE,
                    "(?i)(//|#|/\\*)\\s*(temp|tmp|temporar|just\\s+for\\s+now|bypass|skip\\s+(check|auth|verify))"
                            + "[^\\n]{0,60}"));

    private SecurityRules() {}

    /** 按编号取规则（找不到时返回 null）。 */
    static Rule byId(String id) {
        if (id == null) {
            return null;
        }
        String trimmed = id.trim();
        for (Rule rule : RULES) {
            if (rule.id().equalsIgnoreCase(trimmed)) {
                return rule;
            }
        }
        return null;
    }

    /**
     * 是否应跳过该扩展名的文件（文档类）。
     *
     * @param ext 不含点的小写扩展名；无扩展名传 {@code ""}
     */
    static boolean isDocExt(String ext) {
        return DOC_EXTS.contains(ext);
    }

    /**
     * 规则命中的分级顺序（报告展示用）：级别从高到低，同级按规则编号升序。
     */
    static int compare(Rule left, Rule right) {
        int bySeverity = left.severity().ordinal() - right.severity().ordinal();
        return bySeverity != 0 ? bySeverity : left.id().compareTo(right.id());
    }

    /** 构造一条规则（编译正则；{@code exts} 为 {@code null} 表示适用于全部代码/配置文件）。 */
    private static Rule rule(
            String id,
            String category,
            Severity severity,
            String message,
            String suggestion,
            Set<String> exts,
            String regex) {
        return new Rule(id, category, severity, message, suggestion, Pattern.compile(regex), exts);
    }
}
