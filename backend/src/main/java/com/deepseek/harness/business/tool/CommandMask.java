package com.deepseek.harness.business.tool;

import java.util.regex.Pattern;

/**
 * 命令敏感信息脱敏：命令在<b>发给 AI 解释</b>与<b>写入审计日志</b>前必须先过这里。
 *
 * <p>运维命令里带口令是常态（{@code mysql -uroot -pP@ssw0rd}、{@code curl -H "Authorization: Bearer ..."}、
 * {@code export AWS_SECRET_ACCESS_KEY=...}）。若原样外发，密码会进入第三方模型的请求日志；
 * 若原样入库，则审计表本身变成一份明文口令清单。这与「凭证不进 LLM」是同一条约束。
 *
 * <p>取舍：<b>宁可多遮挡</b>。遮挡只影响可读性，漏遮挡则是真实泄漏。
 */
public final class CommandMask {

    private CommandMask() {}

    /** 按顺序应用：越具体的模式越靠前，避免被通用规则先吃掉上下文。 */
    private static final Pattern[] RULES = {
        // mysql -pPASS / -p PASS（-p 后紧跟的口令；注意排除 -p 后面是端口/参数的情况由调用方接受误遮）
        Pattern.compile("(?i)(\\s-[pP])(?!ort)(\\S+)"),
        // --password=VALUE / --password VALUE
        Pattern.compile("(?i)(--password[=\\s]+)(\\S+)"),
        // Bearer token
        Pattern.compile("(?i)(bearer\\s+)([A-Za-z0-9._~+/-]+=*)"),
        // Authorization: xxx
        Pattern.compile("(?i)(authorization\\s*[:=]\\s*)(\\S+)"),
        // password=xxx / passwd: xxx / secret=xxx / token=xxx / apikey=xxx（含引号包裹）
        Pattern.compile(
                "(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|secret[_-]?key|private[_-]?key)\\s*[:=]\\s*[\"']?)([^\\s\"']+)"),
        // curl -u user:pass
        Pattern.compile("(?i)(\\s-u\\s+[^:\\s]+:)(\\S+)"),
        // AWS Access Key ID
        Pattern.compile("(AKIA[0-9A-Z]{16})"),
    };

    /**
     * 脱敏：命中处保留键名、把值替换为 ***。
     *
     * <p>多次应用直到不再变化（上限 5 轮），防止「一次替换后拼出新的可匹配片段」这种边角情况。
     */
    public static String mask(String command) {
        if (command == null || command.isBlank()) {
            return command;
        }
        String current = command;
        for (int round = 0; round < 5; round++) {
            String next = applyOnce(current);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String applyOnce(String input) {
        String out = input;
        for (int i = 0; i < RULES.length; i++) {
            Pattern p = RULES[i];
            out = switch (i) {
                    // AKIA 整段替换：没有「值分组」的概念
                case 6 -> p.matcher(out).replaceAll("AKIA***");
                    // mysql -pXXX：保留 -p，替换其后
                default -> p.matcher(out).replaceAll("$1***");
            };
        }
        return out;
    }

    /** 是否疑似包含敏感信息（供 UI 提示「已脱敏」）。 */
    public static boolean containsSecret(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        for (Pattern p : RULES) {
            if (p.matcher(command).find()) {
                return true;
            }
        }
        return false;
    }
}
