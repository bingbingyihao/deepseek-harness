package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * 只读工具：对工作区代码做一轮安全检查（静态规则扫描）。
 *
 * <p>定位：**给模型一副确定的「眼睛」**，而不是替模型下结论。工具负责把可疑点稳定地定位到
 * 「文件:行号 + 规则编号 + 修复建议」，模型再读代码判断真假与影响面。因此：
 * <ul>
 *   <li>输出显式标注「规则命中 ≠ 确认漏洞」，并要求模型结合上下文定性（减少误报说成结论）；</li>
 *   <li>规则命中是确定性的（同代码同结果），便于修复后用同一把尺子复扫验证；</li>
 *   <li>只读能力（{@code CAP_READ}）：不写任何文件，只读权限下也可运行。</li>
 * </ul>
 *
 * <p>噪音控制：跳过依赖/构建产物目录（沿用 {@link ToolFs#isNoiseDir} 的口径），
 * 跳过文档类文件（README/*.md 等，其中的「示例密钥」不是真漏洞），
 * 只读文本文件且有单文件大小上限。
 */
@Component
public class SecurityScanTool implements Tool {

    public static final String NAME = "security_scan";

    /** 单次扫描的文件数上限（超出则截断并提示，避免超大仓库把一轮对话拖死）。 */
    private static final int MAX_FILES = 2000;

    /** 单个文件读取上限（与 search_files 一致；更大的文件不做规则匹配）。 */
    private static final long MAX_FILE_BYTES = 512L * 1024;

    /** 每个文件报告的最大命中行数（同一文件重复命中同一规则时收敛）。 */
    private static final int MAX_HITS_PER_FILE = 20;

    /** 报告中的命中总数上限（超出提示「结果过多，请缩小范围」）。 */
    private static final int MAX_FINDINGS = 120;

    /** 每条命中展示的代码片段最大字符数。 */
    private static final int MAX_SNIPPET_CHARS = 200;

    /** 默认最低报告级别：medium（low 需显式打开）。 */
    private static final SecurityRules.Severity DEFAULT_MIN_SEVERITY = SecurityRules.Severity.MEDIUM;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "对工作区代码做安全检查（固定规则集的静态扫描）：定位硬编码凭据/密钥、SQL 与命令注入、"
                + "不安全反序列化、关闭 TLS 校验、XSS 汇聚点、目录穿越、弱加密、越权配置、敏感信息入日志等风险点。"
                + "返回「文件:行号 + 规则编号 + 问题 + 修复建议」。注意：规则命中只是可疑点，"
                + "必须读一下命中处的代码再判断是否真的是漏洞，不要把命中直接当成结论报给用户。"
                + "用户要求「安全扫描/检查漏洞」时，或你改完涉及鉴权、输入校验、SQL/命令拼接、密钥处理的代码后可自行触发。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_READ;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.ofEntries(
                        Map.entry("path", Map.of("type", "string", "description", "限定扫描的子目录相对路径，缺省为整个工作区")),
                        Map.entry(
                                "min_severity",
                                Map.of(
                                        "type",
                                        "string",
                                        "description",
                                        "最低报告级别：high / medium（默认）/ low（low 噪音较多，仅在用户要求全面排查时使用）")),
                        Map.entry(
                                "rules",
                                Map.of(
                                        "type",
                                        "array",
                                        "description",
                                        "只跑指定规则编号，如 [\"SEC001\",\"SEC003\"]；缺省跑全部规则",
                                        "items",
                                        Map.of("type", "string"))),
                        Map.entry("max_files", Map.of("type", "integer", "description", "最多扫描的文件数，默认 " + MAX_FILES))),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        SecurityRules.Severity minSeverity =
                SecurityRules.Severity.parse(text(args, "min_severity"), DEFAULT_MIN_SEVERITY);
        String rel = text(args, "path");
        int maxFiles = Math.max(intArg(args, "max_files", MAX_FILES), 1);

        List<SecurityRules.Rule> rules;
        try {
            rules = selectRules(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        if (rules.isEmpty()) {
            return ToolResult.error("没有可用规则（rules 过滤后为空），请检查规则编号");
        }

        Path base;
        try {
            base = ctx.resolve(rel);
        } catch (IllegalStateException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        if (!Files.isDirectory(base)) {
            return ToolResult.error("目录不存在: " + (rel == null || rel.isBlank() ? "." : rel));
        }

        ScanResult result = new ScanResult();
        try (Stream<Path> stream = Files.walk(base)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (result.files > maxFiles) {
                    break;
                }
                if (!Files.isRegularFile(p) || ToolFs.underNoiseDir(base.relativize(p))) {
                    continue;
                }
                String ext = extOf(p);
                if (SecurityRules.isDocExt(ext)) {
                    continue;
                }
                // 跳过规则集自身的定义文件：其中的正则会命中自己（自匹配误报），
                // 让用户每次扫描都要人工过滤掉一批噪音（见 SEC001/SEC006/SEC011）
                if (isRuleDefinitionFile(p)) {
                    continue;
                }
                List<SecurityRules.Rule> forFile =
                        rules.stream().filter(r -> r.appliesTo(ext)).toList();
                if (forFile.isEmpty()) {
                    continue;
                }
                try {
                    if (Files.size(p) > MAX_FILE_BYTES) {
                        continue;
                    }
                } catch (IOException e) {
                    continue;
                }
                String text;
                try {
                    text = ToolFs.readText(p, MAX_FILE_BYTES);
                } catch (IOException e) {
                    continue; // 二进制/非 UTF-8/读取失败：跳过
                }
                result.files++;
                scanFile(result, p, base, text, forFile);
            }
        } catch (IOException e) {
            return ToolResult.error("扫描失败: " + e.getMessage());
        }

        return ToolResult.ok(render(result, base, minSeverity, rel));
    }

    /** 按 rules 参数筛选规则；编号非法时抛异常。 */
    private List<SecurityRules.Rule> selectRules(JsonNode args) {
        JsonNode node = args == null ? null : args.get("rules");
        if (node == null || node.isNull()) {
            return SecurityRules.RULES;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("rules 必须是字符串数组");
        }
        List<SecurityRules.Rule> selected = new ArrayList<>();
        for (JsonNode item : node) {
            SecurityRules.Rule rule = SecurityRules.byId(item.asText(""));
            if (rule == null) {
                throw new IllegalArgumentException("未知的规则编号: " + item.asText(""));
            }
            if (!selected.contains(rule)) {
                selected.add(rule);
            }
        }
        return selected;
    }

    /** 扫描单个文件的全部规则（同一行命中多条规则时都记录，便于完整修复）。 */
    private void scanFile(ScanResult result, Path file, Path base, String text, List<SecurityRules.Rule> rules) {
        List<String> lines = ToolFs.splitLines(text);
        String display = ToolFs.displayPath(base, file);
        Map<SecurityRules.Rule, Integer> perFile = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            for (SecurityRules.Rule rule : rules) {
                if (!rule.pattern().matcher(line).find()) {
                    continue;
                }
                int count = perFile.merge(rule, 1, Integer::sum);
                if (count > MAX_HITS_PER_FILE) {
                    continue;
                }
                if (result.findings.size() >= MAX_FINDINGS) {
                    result.overflow = true;
                    continue;
                }
                result.findings.add(new Finding(rule, display, i + 1, snippet(line)));
            }
        }
    }

    /** 渲染报告：按级别分组，并给出「命中数/文件数」与后续动作建议。 */
    private String render(ScanResult result, Path base, SecurityRules.Severity minSeverity, String rel) {
        List<Finding> shown = result.findings.stream()
                .filter(f -> f.rule().severity().ordinal() <= minSeverity.ordinal())
                .sorted(Comparator.comparing((Finding f) -> f.rule(), SecurityRules::compare)
                        .thenComparing(Finding::file)
                        .thenComparingInt(Finding::line))
                .toList();

        StringBuilder sb = new StringBuilder();
        String scope = rel == null || rel.isBlank() ? "整个工作区" : rel;
        sb.append("安全检查（静态规则扫描）结果｜范围：")
                .append(scope)
                .append("｜扫描文件：")
                .append(result.files)
                .append(" 个\n");
        long high = count(result, SecurityRules.Severity.HIGH);
        long medium = count(result, SecurityRules.Severity.MEDIUM);
        long low = count(result, SecurityRules.Severity.LOW);
        sb.append("命中统计：高危 ")
                .append(high)
                .append(" / 中危 ")
                .append(medium)
                .append(" / 低危 ")
                .append(low)
                .append("（本次报告最低级别：")
                .append(minSeverity.label())
                .append("）\n\n");

        if (shown.isEmpty()) {
            sb.append("未发现达到该级别的可疑点。\n");
            if (low > 0 && minSeverity != SecurityRules.Severity.LOW) {
                sb.append("（另有 ").append(low).append(" 条低危提示未展示，需要全面排查时可传 min_severity=low）\n");
            }
        } else {
            SecurityRules.Severity current = null;
            for (Finding finding : shown) {
                if (finding.rule().severity() != current) {
                    current = finding.rule().severity();
                    sb.append("## ").append(current.label()).append("\n");
                }
                sb.append("- [")
                        .append(finding.rule().id())
                        .append("][")
                        .append(finding.rule().category())
                        .append("] ")
                        .append(finding.file())
                        .append(":")
                        .append(finding.line())
                        .append("\n  ")
                        .append(finding.rule().message())
                        .append("\n  片段：")
                        .append(finding.snippet())
                        .append("\n  建议：")
                        .append(finding.rule().suggestion())
                        .append("\n");
            }
        }

        if (result.overflow) {
            sb.append("\n…（命中过多，仅报告前 ").append(MAX_FINDINGS).append(" 条；请缩小 path 范围或按 rules 分批扫描）\n");
        }
        if (result.files > MAX_FILES) {
            sb.append("\n…（文件数超过上限，本次仅扫描部分文件；可用 path 缩小范围）\n");
        }

        sb.append("\n提醒：以上是规则命中，不等同于确认的漏洞。请读一下命中处的代码，结合调用链与数据来源判断是否为真实问题，" + "再决定是否修复；确认为误报的请在结论中说明原因。\n");
        if (high > 0) {
            sb.append("存在高危项：如用户需要修复，建议按「先高危后低危」逐条处理，修完用同样的扫描命令复验。\n");
        }
        return sb.toString();
    }

    private static long count(ScanResult result, SecurityRules.Severity severity) {
        return result.findings.stream()
                .filter(f -> f.rule().severity() == severity)
                .count();
    }

    /** 命中行的片段（去首尾空白并截断，避免把整行巨型代码塞进上下文）。 */
    private static String snippet(String line) {
        String trimmed = line.trim();
        return trimmed.length() > MAX_SNIPPET_CHARS ? trimmed.substring(0, MAX_SNIPPET_CHARS) + "…" : trimmed;
    }

    /**
     * 是否为安全检查规则集自身的定义文件。
     *
     * <p>规则定义里写的是「用来匹配问题的正则字面量」，这些字面量会被同一套规则命中
     * （例如定义「硬编码凭据」的那一行本身含 {@code password = "..."} 形状的样例），
     * 属于结构性自匹配误报。规则集自身不是「待检查的业务代码」，因此整体跳过。
     */
    private static boolean isRuleDefinitionFile(Path file) {
        String name = file.getFileName().toString();
        return "SecurityRules.java".equals(name) || "SecurityRulesTest.java".equals(name);
    }

    /** 小写扩展名（不含点）；无扩展名返回空串。 */
    private static String extOf(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1);
    }

    private static String text(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static int intArg(JsonNode args, String field, int defaultValue) {
        JsonNode node = args == null ? null : args.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return node.isNumber() ? node.asInt() : defaultValue;
    }

    /** 一条命中。 */
    private record Finding(SecurityRules.Rule rule, String file, int line, String snippet) {}

    /** 扫描过程中的累计状态。 */
    private static final class ScanResult {
        private final List<Finding> findings = new ArrayList<>();
        private int files;
        private boolean overflow;
    }
}
