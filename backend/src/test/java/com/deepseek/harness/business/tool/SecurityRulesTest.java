package com.deepseek.harness.business.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * 安全检查规则集测试。
 *
 * <p>规则是「确定性定位」的基石：漏报会让安全检查形同虚设，误报则会让模型与用户不再信任结论。
 * 因此这里对每类规则都固定了「应命中」与「不应命中」的样本（含占位符、环境变量等常见误报源）。
 */
class SecurityRulesTest {

    private final SecurityScanTool tool = new SecurityScanTool();

    /** 某行代码命中的规则编号集合。 */
    private Set<String> hitIds(String line) {
        return SecurityRules.RULES.stream()
                .filter(rule -> rule.pattern().matcher(line).find())
                .map(SecurityRules.Rule::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void assertHits(String id, String line) {
        assertTrue(hitIds(line).contains(id), "应命中 " + id + "，实际 " + hitIds(line) + "： " + line);
    }

    private void assertNoHits(String line) {
        Set<String> hits = hitIds(line);
        assertTrue(hits.isEmpty(), "不应命中任何规则，实际 " + hits + "： " + line);
    }

    @Test
    void 规则编号唯一且描述完整() {
        Set<String> ids =
                SecurityRules.RULES.stream().map(SecurityRules.Rule::id).collect(Collectors.toSet());
        assertEquals(SecurityRules.RULES.size(), ids.size(), "规则编号必须唯一: " + ids);
        for (SecurityRules.Rule rule : SecurityRules.RULES) {
            assertNotNull(rule.category());
            assertNotNull(rule.severity());
            assertFalse(rule.message().isBlank(), rule.id() + " 缺少问题描述");
            assertFalse(rule.suggestion().isBlank(), rule.id() + " 缺少修复建议");
            assertTrue(rule.id().matches("SEC\\d{3}"), "规则编号格式应为 SECnnn: " + rule.id());
        }
    }

    @Test
    void 硬编码凭据可识别且放过占位符() {
        assertHits("SEC001", "private String password = \"hunter2secret\";");
        assertHits("SEC002", "String key = \"AKIAIOSFODNN7EXAMPLE\";");
        assertHits("SEC002", "apiKey = \"sk-abcdefghijklmnopqrstuvwx\";");

        // 占位符与环境变量引用不算硬编码凭据（否则安全检查会被噪音淹没）
        assertNoHits("spring.datasource.password=${DB_PASSWORD}");
        assertNoHits("password: \"your-password-here\"");
        assertNoHits("apiKey = \"changeme\"");
        assertNoHits("password = \"\"");
    }

    @Test
    void 注入类问题可识别() {
        assertHits("SEC003", "String sql = \"SELECT * FROM users WHERE id = \" + userId;");
        assertHits("SEC003", "String q = f\"SELECT * FROM t WHERE name = {name}\";");
        assertHits("SEC004", "Runtime.getRuntime().exec(\"ping \" + host);");
        assertHits("SEC004", "subprocess.run(cmd, shell=True)");
        assertHits("SEC016", "SELECT * FROM t WHERE a = 1 OR 1=1");
    }

    /**
     * SEC003 的降噪回归：拼接中文业务异常消息不是 SQL 注入。
     *
     * <p>早期规则把「{@code + id / + name / + user}」这类拼接无条件视为注入，
     * 于是 {@code throw new BizException(404, "记录不存在: " + id)} 这类极常见的写法
     * 全部被报成高危——本仓库自扫时这一类占了全部 SEC003 命中，真实问题反而被淹没。
     * 现在要求拼接变量必须出现在 SQL 语境（SELECT/WHERE/INSERT 等同现）里才算命中。
     */
    @Test
    void 中文业务异常消息拼接不应报为SQL注入() {
        assertNoHits("throw new BizException(404, \"记录不存在: \" + id);");
        assertNoHits("throw new BizException(400, \"缺少参数: \" + name);");
        assertNoHits("return ToolResult.error(\"未知的工具: \" + name);");
        assertNoHits("sb.append(\"已完成 \" + count + \" 处编辑，涉及 \" + files + \" 个文件\");");
        assertNoHits("log.warn(\"会话 {} 越权调用: {}\", sessionId, name);");
    }

    /** 收紧后仍必须抓得住真正的 SQL 拼接（不能把规则改废）。 */
    @Test
    void 真实的SQL语境拼接仍可识别() {
        // 字面量 SQL 后直接接拼接
        assertHits("SEC003", "String sql = \"SELECT * FROM users WHERE id = \" + userId;");
        // SQL 关键字与拼接变量同时出现在一个表达式里
        assertHits("SEC003", "String q = \"select name from t where id = \" + id;");
        assertHits("SEC003", "String q = \"WHERE status = \" + status;");
        assertHits("SEC003", "String q = \"order by \" + sort;");
        // Python f-string
        assertHits("SEC003", "q = f\"SELECT * FROM t WHERE name = {name}\"");
    }

    @Test
    void 不安全反序列化与关闭传输校验可识别() {
        assertHits("SEC005", "ObjectInputStream ois = new ObjectInputStream(input);");
        assertHits("SEC005", "data = pickle.loads(raw)");
        assertHits("SEC005", "conf = yaml.load(f)");
        assertHits("SEC006", "requests.get(url, verify=False)");
        assertHits("SEC006", "rejectUnauthorized: false");
    }

    @Test
    void 弱加密与前端汇聚点可识别() {
        assertHits("SEC007", "MessageDigest.getInstance(\"MD5\")");
        assertHits("SEC007", "hashlib.md5(data)");
        assertHits("SEC008", "el.innerHTML = userInput;");
        assertHits("SEC008", "dangerouslySetInnerHTML={{ __html: html }}");
        assertHits("SEC008", "<div v-html=\"raw\"></div>");
    }

    @Test
    void 访问控制与配置类问题可识别() {
        assertHits("SEC011", "http.csrf().disable();");
        assertHits("SEC011", "@PermitAll");
        assertHits("SEC012", "config.setAllowedOrigins(\"*\");");
        assertHits("SEC013", "log.info(\"login with password={}\", password);");
        assertHits("SEC014", "claims = jwt.decode(token, verify=False)");
        assertHits("SEC015", "debug: true");
        assertHits("SEC018", "String url = \"http://api.example.org/v1\";");
    }

    @Test
    void 低危提示可识别() {
        assertHits("SEC017", "// TODO: fix security bypass before release");
        assertHits("SEC019", "String token = Integer.toHexString(Math.random() ...);");
        assertHits("SEC020", "// temp bypass check for now");
    }

    @Test
    void 正常代码不应误报() {
        assertNoHits("String name = user.getName();");
        assertNoHits("logger.info(\"user {} logged in\", userId);");
        assertNoHits("int hash = Objects.hash(a, b);");
        assertNoHits("public class UserService {");
        assertNoHits("List<String> names = new ArrayList<>();");
        assertNoHits("return ResponseEntity.ok(result);");
        // 内网与回环地址不该被当成明文外联
        assertNoHits("String base = \"http://localhost:8080/api\";");
        assertNoHits("String base = \"http://127.0.0.1:5173\";");
    }

    @Test
    void 规则按适用扩展名过滤() {
        SecurityRules.Rule sqlRule = SecurityRules.byId("SEC003");
        assertNotNull(sqlRule);
        assertTrue(sqlRule.appliesTo("java"));
        assertFalse(sqlRule.appliesTo("jpg"));

        // 未限定扩展名的规则适用于全部代码/配置文件
        SecurityRules.Rule secretRule = SecurityRules.byId("SEC001");
        assertNotNull(secretRule);
        assertTrue(secretRule.appliesTo("yml"));
        assertTrue(secretRule.appliesTo(""));
    }

    @Test
    void 文档类扩展名被跳过() {
        for (String ext : new String[] {"md", "markdown", "txt", "rst"}) {
            assertTrue(SecurityRules.isDocExt(ext), ext + " 应作为文档跳过");
        }
        for (String ext : new String[] {"java", "ts", "yml", "sql"}) {
            assertFalse(SecurityRules.isDocExt(ext), ext + " 不应被当作文档");
        }
    }

    @Test
    void 级别解析大小写不敏感且可回退() {
        assertEquals(SecurityRules.Severity.HIGH, SecurityRules.Severity.parse("HIGH", SecurityRules.Severity.MEDIUM));
        assertEquals(SecurityRules.Severity.LOW, SecurityRules.Severity.parse("low", SecurityRules.Severity.MEDIUM));
        assertEquals(
                SecurityRules.Severity.MEDIUM, SecurityRules.Severity.parse("不存在的级别", SecurityRules.Severity.MEDIUM));
        assertEquals(SecurityRules.Severity.MEDIUM, SecurityRules.Severity.parse(null, SecurityRules.Severity.MEDIUM));
    }

    @Test
    void 按编号取规则不区分大小写() {
        assertNotNull(SecurityRules.byId("sec001"));
        assertNotNull(SecurityRules.byId(" SEC001 "));
        assertEquals(null, SecurityRules.byId("SEC999"));
        assertEquals(null, SecurityRules.byId(null));
    }

    /** 工具本身应属于只读类别，且参数 schema 合法。 */
    @Test
    void 安全检查工具为只读且schema合法() {
        assertEquals(SecurityScanTool.NAME, tool.name());
        assertEquals(ToolRegistry.CAP_READ, tool.capability());
        assertEquals("object", tool.parameters().get("type"));
        assertNotNull(tool.parameters().get("properties"));
        assertTrue(tool.description().toLowerCase(Locale.ROOT).contains("安全"));
    }
}
