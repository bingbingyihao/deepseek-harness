package com.deepseek.harness.business.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 远程命令风险分级与复合命令拆段（<b>确定性规则，不经模型</b>）。
 *
 * <p>为什么必须拆段：一条命令可以是 {@code ls -la && cp a a.bak && systemctl restart nginx}。
 * 若只看开头，判为「只读」就会把后面的重启操作一起放行；{@code echo ok; rm -rf /data} 同理。
 * 因此按 {@code ; && || | & 换行} 切分，逐段判级取<b>最高</b>级。
 *
 * <p>这个分级同时用于三处：审批卡片展示（用户据以判断）、默认选项（高危默认「我来执行」）、
 * 以及禁止规则硬拦截。它与 {@code RunCommandTool} 的本地黑名单刻意分开：
 * 目标是不特定生产服务器，判定必须更严。
 */
public final class RemoteRisk {

    /** 只读：不改动任何状态。 */
    public static final String READ = "read";

    /** 变更：改配置/装软件/重启服务等。 */
    public static final String CHANGE = "change";

    /** 高危：极易影响可访问性（SSH/防火墙/关机/删用户）或不可恢复。 */
    public static final String DANGEROUS = "dangerous";

    /** 禁止：无论用户如何选择都不执行（可通过手动执行自行处理）。 */
    public static final String BLOCKED = "blocked";

    private RemoteRisk() {}

    /** 只读命令前缀白名单（按命令名精确匹配首词）。 */
    private static final List<String> READ_COMMANDS = List.of(
            "ls",
            "ll",
            "cat",
            "head",
            "tail",
            "less",
            "more",
            "wc",
            "grep",
            "egrep",
            "fgrep",
            "find",
            "stat",
            "df",
            "du",
            "free",
            "uptime",
            "uname",
            "hostname",
            "whoami",
            "id",
            "pwd",
            "date",
            "echo",
            "printf",
            "ps",
            "top",
            "htop",
            "ss",
            "netstat",
            "lsof",
            "ip",
            "ifconfig",
            "ping",
            "dig",
            "nslookup",
            "curl",
            "wget",
            "env",
            "printenv",
            "which",
            "whereis",
            "type",
            "tree",
            "md5sum",
            "sha256sum",
            "awk",
            "sed",
            "sort",
            "uniq",
            "diff",
            "cmp",
            "journalctl",
            "dmesg",
            "vmstat",
            "iostat",
            "mpstat",
            "sar",
            "systemctl",
            "service",
            "docker",
            "podman",
            "kubectl",
            "nginx",
            "mysql",
            "redis-cli",
            "node",
            "java",
            "python3",
            "git",
            "rpm",
            "dpkg",
            "crontab");

    /** 变更类关键字（出现在任一子命令中即至少为 change）。 */
    private static final List<String> CHANGE_KEYWORDS = List.of(
            "install",
            "remove",
            "purge",
            "upgrade",
            "update",
            "restart",
            "reload",
            "start",
            "stop",
            "enable",
            "disable",
            "chmod",
            "chown",
            "chgrp",
            "mkdir",
            "rmdir",
            "touch",
            "cp",
            "mv",
            "ln",
            "tar",
            "unzip",
            "gzip",
            "docker run",
            "docker rm",
            "docker stop",
            "docker start",
            "docker compose",
            "docker-compose",
            "kubectl apply",
            "kubectl delete",
            "kubectl scale",
            "systemctl daemon-reload",
            "sysctl",
            "export ",
            "setenforce",
            "ufw allow",
            "firewall-cmd",
            "iptables",
            "nohup",
            ">",
            ">>");

    /** 高危关键字：命中即需二次确认，且默认选项为「我来执行」。 */
    private static final List<String> DANGEROUS_KEYWORDS = List.of(
            "sshd_config",
            "ssh_config",
            "authorized_keys",
            "visudo",
            "sudoers",
            "/etc/passwd",
            "/etc/shadow",
            "userdel",
            "groupdel",
            "usermod",
            "iptables -f",
            "iptables -F",
            "ufw disable",
            "firewall-cmd --panic",
            "systemctl mask",
            "shutdown",
            "reboot",
            "halt",
            "poweroff",
            "init 0",
            "init 6",
            "swapoff",
            "umount",
            "/etc/fstab",
            "docker system prune",
            "docker volume rm",
            "truncate",
            "dd ",
            "> /dev/sd",
            "mkfs",
            "drop database",
            "drop table",
            "truncate table",
            "delete from",
            "flushall",
            "/etc/nginx",
            "/etc/mysql",
            "rm -rf /",
            "rm -rf /*",
            ":(){",
            "chmod -R 777 /",
            "chown -R",
            "crontab -r");

    /**
     * 正则形式的禁止规则（不可绕过，只能由用户手动执行）。
     *
     * <p>{@code rm -rf /} 的终止符要覆盖引号、分号、管道等常见收尾：命令可能被包在
     * {@code awk 'BEGIN{system("rm -rf /")}'} 这类程序体里，仅匹配「空白或结尾」会漏判。
     */
    private static final List<Pattern> BLOCKED_PATTERNS = List.of(
            Pattern.compile(
                    "rm\\s+(-[a-zA-Z]*[rf][a-zA-Z]*\\s+)+/(\\s|$|\\*|\"|'|;|&|\\||\\)|`)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bmkfs(\\.\\w+)?\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bdd\\b[^\\n]*\\bof=/dev/(sd|nvme|hd|vd)", Pattern.CASE_INSENSITIVE),
            Pattern.compile(">\\s*/dev/(sd|nvme|hd|vd)", Pattern.CASE_INSENSITIVE),
            Pattern.compile(":\\(\\)\\s*\\{", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bchmod\\s+-R\\s+0?777\\s+/", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bgit\\s+push\\b[^\\n]*--force", Pattern.CASE_INSENSITIVE));
    /**
     * 只读命令的「参数级写意图」标记：首词虽属只读白名单，但这些参数本身就是写 / 删 / 起子进程操作。
     *
     * <p>为什么必须单独列：早期的写意图检查只看重定向、{@code tee} 与动词表，而
     * {@code find -delete}、{@code sed -i}、{@code crontab -r}、{@code git reset --hard}
     * 这类命令的破坏力<b>全在参数里</b>，首词却是白名单里的「只读命令」，于是整条被判成只读。
     * 后果是「只读自动」策略下它们被直接放到绑定服务器上执行，且审批卡片还标着「只读」。
     */
    private static final List<String> READ_ARG_WRITE_FLAGS = List.of(
            // find：删除 / 执行任意命令 / 就地改写输出
            " -delete",
            " -exec",
            " -execdir",
            " -ok",
            " -okdir",
            " -fprint",
            " -fprintf",
            " -fls",
            // sed / awk：就地改写、程序体内任意语句（含 system() 起子进程）
            "sed -i",
            "sed --in-place",
            " --in-place",
            "awk -i",
            // crontab / git：定时任务与历史改写
            "crontab -r",
            "crontab -e",
            " reset --hard",
            " reset --soft",
            " reset --keep",
            " push ",
            " push",
            " checkout --",
            " clean -",
            "filter-branch",
            " update-ref -d",
            // docker / kubectl / systemd：子命令里带删除、清理、屏蔽
            " prune",
            " rmi ",
            " volume rm",
            " system prune",
            " scale --replicas=0",
            " mask ",
            " unmask ",
            // 各类客户端自带写能力：-e / --eval / -c 可执行任意语句或代码
            "mysql -e",
            "mysql --execute",
            "psql -c",
            "psql --command",
            "redis-cli flushall",
            "redis-cli flushdb",
            "redis-cli shutdown",
            "flushall",
            "flushdb",
            "python3 -c",
            "python -c",
            "node -e",
            "node --eval",
            // 程序体内起子进程：awk/sed 的 system()/exec()、PHP 的 shell_exec 等，
            // 破坏力同样全在参数里，首词（awk/sed）却都在只读白名单
            "system(",
            "exec(",
            "popen(",
            "passthru(",
            "shell_exec");

    /** 是否命中禁止规则（命中则任何审批选项都不执行）。 */
    public static boolean isBlocked(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        return BLOCKED_PATTERNS.stream().anyMatch(p -> p.matcher(command).find());
    }

    /** 复合命令拆段：按 ; && || | & 与换行切分（保留引号内的内容尽量简单化处理）。 */
    public static List<String> splitSegments(String command) {
        List<String> out = new ArrayList<>();
        if (command == null || command.isBlank()) {
            return out;
        }
        for (String line : command.split("[\\r\\n]+")) {
            for (String seg : line.split(";|&&|\\|\\||\\||&")) {
                String trimmed = seg.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        return out.isEmpty() ? List.of(command.trim()) : out;
    }

    /**
     * 整条命令的风险等级：逐段判级取最高。
     *
     * <p>用序号比较而非字符串比较，避免 "change" &lt; "dangerous" 这类字典序陷阱。
     */
    public static String levelOf(String command) {
        if (command == null || command.isBlank()) {
            return READ;
        }
        // 禁止规则先于拆段判定整条命令：拆段只按 ; && || | & 与换行切分，
        // 而 find -exec rm {} \; 这类命令的破坏性藏在同一个「段」里，
        // 若只逐段判级，段内的禁止模式仍会命中，但下面这行确保它不会被只读意图提前短路。
        if (isBlocked(command)) {
            return BLOCKED;
        }
        int worst = 0;
        for (String segment : splitSegments(command)) {
            worst = Math.max(worst, rank(levelOfSegment(segment)));
        }
        return switch (worst) {
            case 4 -> BLOCKED;
            case 3 -> DANGEROUS;
            case 2 -> CHANGE;
            default -> READ;
        };
    }

    /** 风险等级 → 中文标签（前端直接展示）。 */
    public static String labelOf(String level) {
        return switch (level == null ? "" : level) {
            case BLOCKED -> "禁止";
            case DANGEROUS -> "高危";
            case CHANGE -> "变更";
            default -> "只读";
        };
    }

    /** 是否属于「必须人工逐条确认」的等级（change/dangerous 均需）。 */
    public static boolean needsStrictReview(String level) {
        return CHANGE.equals(level) || DANGEROUS.equals(level) || BLOCKED.equals(level);
    }

    /**
     * 单段判断，顺序很重要：
     *
     * <ol>
     *   <li>禁止规则 → BLOCKED
     *   <li><b>只读意图优先</b>：首词在只读表且不带任何写意图标记 → READ。
     *       这一步必须排在高危关键字之前，否则 {@code ls -la /etc/nginx} 这类「只是看」的命令
     *       会因为路径出现在高危关键字里被判成高危，把审批噪音放大到不可用。
     *   <li>sudo/su、高危关键字、写系统目录、rm → DANGEROUS
     *   <li>变更关键字 → CHANGE
     *   <li>其余未知命令 → 保守按 CHANGE（不当作只读放行）
     * </ol>
     */
    private static String levelOfSegment(String segment) {
        String s = segment.toLowerCase();
        if (BLOCKED_PATTERNS.stream().anyMatch(p -> p.matcher(segment).find())) {
            return BLOCKED;
        }
        // 删除类参数即使首词只读也要按高危：find -delete / -exec rm 与直接 rm 的后果等价
        if (isMassDeleteIntent(s)) {
            return DANGEROUS;
        }
        // 只读意图：命令本身只读且不带写标记 → 无论参数里出现什么路径都只是「看」
        if (isReadOnlyIntent(s)) {
            return READ;
        }
        // sudo/su 一律高危：无论后面跟什么，权限面已经放大
        if (s.startsWith("sudo ") || s.equals("sudo") || s.startsWith("su ") || s.equals("su")) {
            return DANGEROUS;
        }
        if (DANGEROUS_KEYWORDS.stream().anyMatch(k -> s.contains(k.toLowerCase()))) {
            return DANGEROUS;
        }
        if (isWriteToSystemDir(s)) {
            return DANGEROUS;
        }
        if (s.contains("rm ") || s.startsWith("rm")) {
            return DANGEROUS;
        }
        if (CHANGE_KEYWORDS.stream().anyMatch(k -> s.contains(k.toLowerCase()))) {
            return CHANGE;
        }
        // 首词虽在只读表，但上面已排除「只读意图」（说明带写标记，如 git push / docker prune）：
        // 这种情况不能回落成 READ——那正是历史漏判的最终出口，保守按 CHANGE 处理。
        return CHANGE;
    }

    /**
     * 是否为「批量删除意图」：首词只读但参数在删文件（find -delete / -exec rm / -ok rm）。
     *
     * <p>独立成方法并被提到只读判断之前，是因为删除的后果不可逆：
     * {@code find /data -delete} 与 {@code rm -rf /data} 等价，不应因为首词是 find 就降级。
     */
    private static boolean isMassDeleteIntent(String lowerSegment) {
        if (lowerSegment.contains(" -delete")) {
            return true;
        }
        boolean execLike = lowerSegment.contains(" -exec")
                || lowerSegment.contains(" -execdir")
                || lowerSegment.contains(" -ok")
                || lowerSegment.contains(" -okdir");
        if (!execLike) {
            return false;
        }
        // -exec 不一定是删除（如 -exec ls {} \;），只在命令体里出现删除类操作时升级
        return lowerSegment.contains("rm ")
                || lowerSegment.contains("rmdir")
                || lowerSegment.contains("shred")
                || lowerSegment.contains("truncate")
                || lowerSegment.contains("dd ");
    }
    /**
     * 是否只是「看」：首词属于只读命令表，且不出现任何写意图标记。
     *
     * <p>三层判定缺一不可：重定向、{@code tee}、以及**参数级写标记**。
     * 最后一项是历史漏判的根因——{@code find -delete} / {@code sed -i} / {@code crontab -r}
     * 的首词都是只读命令，破坏力全在参数里（见 {@link #READ_ARG_WRITE_FLAGS}）。
     */
    private static boolean isReadOnlyIntent(String lowerSegment) {
        if (!READ_COMMANDS.contains(firstWord(lowerSegment))) {
            return false;
        }
        // 重定向即写：ls > file 不再是只读
        if (lowerSegment.contains(">")) {
            return false;
        }
        if (lowerSegment.contains(" tee ") || lowerSegment.startsWith("tee ")) {
            return false;
        }
        // 参数级写意图：首词虽只读，但参数在删文件 / 就地改写 / 起子进程 / 改历史
        if (READ_ARG_WRITE_FLAGS.stream().anyMatch(lowerSegment::contains)) {
            return false;
        }
        // 出现任一变更动作词即认为有写意图（如 systemctl restart / docker run / apt install）
        return CHANGE_KEYWORDS.stream().noneMatch(k -> !isPathKey(k) && lowerSegment.contains(k.toLowerCase()));
    }

    /** 写系统目录（仅在非只读意图时才会走到这里）。 */
    private static boolean isWriteToSystemDir(String lowerSegment) {
        boolean writes = lowerSegment.contains(">")
                || lowerSegment.contains(" tee ")
                || lowerSegment.contains("cp ")
                || lowerSegment.contains("mv ")
                || lowerSegment.contains("sed -i");
        if (!writes) {
            return false;
        }
        return lowerSegment.contains("/etc/") || lowerSegment.contains("/boot/") || lowerSegment.contains("/usr/");
    }

    /** 变更关键字表中的纯路径项（如 /etc/nginx）：它们只提示「目标敏感」，本身不构成写意图。 */
    private static boolean isPathKey(String keyword) {
        return keyword.startsWith("/");
    }

    /** 取首词（跳过 VAR=value 前缀与 env 赋值），用于匹配只读命令表。 */
    private static String firstWord(String segment) {
        String[] parts = segment.trim().split("\\s+");
        for (String part : parts) {
            if (part.isEmpty() || part.contains("=")) {
                continue; // 跳过 FOO=bar 这类环境变量前缀
            }
            // 去掉路径前缀，如 /usr/bin/ls → ls
            int slash = part.lastIndexOf('/');
            return (slash >= 0 ? part.substring(slash + 1) : part).toLowerCase();
        }
        return "";
    }

    private static int rank(String level) {
        return switch (level == null ? "" : level) {
            case BLOCKED -> 4;
            case DANGEROUS -> 3;
            case CHANGE -> 2;
            default -> 1;
        };
    }
}
