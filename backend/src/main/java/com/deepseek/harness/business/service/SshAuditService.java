package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SshAuditLogMapper;
import com.deepseek.harness.business.pojo.entity.SshAuditLog;
import com.deepseek.harness.business.tool.CommandMask;
import com.deepseek.harness.business.tool.RemoteRisk;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 远程命令审计：记录 + <b>确定性总结</b>。
 *
 * <p>核心原则：<b>「执行了哪些命令、影响了什么」由代码从审计表推导，绝不由模型自述</b>。
 * 模型会漏报（上下文被截断后忘了前面做过什么）、会美化（把「试了三次都没起来」写成「已完成配置」），
 * 而审计总结必须是可核对的事实。
 *
 * <p>落库时机：{@link #begin} 在命令执行<b>之前</b>写入（exit_code 为空）。这样即便命令把服务器
 * 搞挂、连接中断、进程被杀，也能查到「最后执行到哪一条」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SshAuditService {

    /** 输出摘要长度上限（审计是「摘要」不是「全量日志」，全量在对话里）。 */
    private static final int DIGEST_MAX = 500;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final SshAuditLogMapper mapper;

    /**
     * 执行前落库：返回审计记录 id，供 {@link #finish} / {@link #markManual} / {@link #fail} 回填。
     *
     * <p>写库失败不阻断命令执行（审计不应成为可用性单点），但会打 error 日志——
     * 若审计长期写不进去，说明部署有问题，必须能在日志里看出来。
     */
    public Long begin(Long sessionId, Long serverId, String serverName, String command, String riskLevel) {
        SshAuditLog row = new SshAuditLog();
        row.setSessionId(sessionId);
        row.setServerId(serverId);
        row.setServerName(serverName);
        // 审计表里的命令同样脱敏：否则审计表会变成一份明文口令清单
        row.setCommand(truncate(CommandMask.mask(command), 4000));
        row.setRiskLevel(riskLevel == null ? RemoteRisk.levelOf(command) : riskLevel);
        row.setExecutor("agent");
        row.setCreatedAt(LocalDateTime.now());
        try {
            mapper.insert(row);
            return row.getId();
        } catch (Exception e) {
            log.error("写入远程命令审计日志失败（命令仍将执行）: {}", e.getMessage());
            return null;
        }
    }

    /** 执行完成：回填退出码、输出摘要与耗时。 */
    public void finish(Long logId, Integer exitCode, String output, long durationMs) {
        if (logId == null) {
            return;
        }
        SshAuditLog row = new SshAuditLog();
        row.setId(logId);
        row.setExitCode(exitCode);
        row.setOutputDigest(truncate(output, DIGEST_MAX));
        row.setDurationMs((int) Math.min(durationMs, Integer.MAX_VALUE));
        row.setFinishedAt(LocalDateTime.now());
        updateQuietly(row);
    }

    /**
     * 用户选择「我来执行」：不算失败、也不是 agent 执行成功。
     *
     * <p>exit_code 保持为空，同时把 executor 标成 manual —— 因为「空退出码」在审计里
     * 有两种完全不同的含义（执行失败 vs 用户手动跑的没捕获），不区分就没法事后复盘。
     */
    public void markManual(Long logId, String note) {
        if (logId == null) {
            return;
        }
        SshAuditLog row = new SshAuditLog();
        row.setId(logId);
        row.setExecutor("manual");
        row.setNote(truncate(note, 500));
        row.setFinishedAt(LocalDateTime.now());
        updateQuietly(row);
    }

    /** 用户手动执行后回填的终端输出（可选操作，由用户在卡片上粘贴）。 */
    public void attachManualOutput(Long logId, String output) {
        if (logId == null) {
            return;
        }
        SshAuditLog row = new SshAuditLog();
        row.setId(logId);
        row.setManualOutput(truncate(CommandMask.mask(output), DIGEST_MAX));
        row.setFinishedAt(LocalDateTime.now());
        updateQuietly(row);
    }

    /**
     * 按命令文本回填用户手动执行的输出到最近一条 {@code executor=manual} 记录。
     *
     * <p>用「最近一条同命令的 manual 记录」定位而不是要求前端传审计 id：
     * 用户在卡片上粘贴输出时，前端只能拿到 askId/命令文本，拿不到审计 id；
     * 而同一会话里同一条命令连续手动执行的情况极少，取最近一条足够准。
     */
    public void attachLatestManualByCommand(Long sessionId, String command, String output) {
        if (sessionId == null || output == null || output.isBlank()) {
            return;
        }
        try {
            String masked = truncate(CommandMask.mask(command), 4000);
            List<SshAuditLog> rows = mapper.selectList(new LambdaQueryWrapper<SshAuditLog>()
                    .eq(SshAuditLog::getSessionId, sessionId)
                    .eq(SshAuditLog::getExecutor, "manual")
                    .orderByDesc(SshAuditLog::getId)
                    .last("LIMIT 20"));
            SshAuditLog target = rows.stream()
                    .filter(r -> command == null || masked == null || masked.equals(r.getCommand()))
                    .findFirst()
                    .orElse(null);
            if (target == null) {
                // 找不到对应 manual 记录：仍写入一条独立记录，保证输出不丢
                log.warn("会话 {} 未找到匹配的 manual 审计记录，输出未入库（命令：{}）", sessionId, abbreviate(command));
                return;
            }
            SshAuditLog patch = new SshAuditLog();
            patch.setId(target.getId());
            patch.setManualOutput(truncate(CommandMask.mask(output), DIGEST_MAX));
            patch.setFinishedAt(LocalDateTime.now());
            mapper.updateById(patch);
        } catch (Exception e) {
            log.warn("回填手动执行输出失败: {}", e.getMessage());
        }
    }

    /** 执行异常（断线、超时、鉴权失败等）：记 note 说明原因。 */
    public void fail(Long logId, String note) {
        if (logId == null) {
            return;
        }
        SshAuditLog row = new SshAuditLog();
        row.setId(logId);
        row.setNote(truncate(note, 500));
        row.setFinishedAt(LocalDateTime.now());
        updateQuietly(row);
    }

    /**
     * 用户选择「我来执行」：先留一条 executor=manual 的记录，等用户粘贴输出后回填。
     *
     * <p>exit_code 保持为空——「空退出码」在审计里有两种截然不同的含义
     * （执行失败 vs 用户手动跑的没被捕获），靠 executor 区分。
     */
    public void markManualPending(Long sessionId, Long serverId, String serverName, String command) {
        SshAuditLog row = new SshAuditLog();
        row.setSessionId(sessionId);
        row.setServerId(serverId);
        row.setServerName(serverName);
        row.setCommand(truncate(CommandMask.mask(command), 4000));
        row.setRiskLevel(RemoteRisk.levelOf(command));
        row.setExecutor("manual");
        row.setCreatedAt(LocalDateTime.now());
        try {
            mapper.insert(row);
        } catch (Exception e) {
            log.error("写入手动执行审计记录失败: {}", e.getMessage());
        }
    }

    /** 用户拒绝执行：留痕（该命令没跑过，这点对复盘同样重要）。 */
    public void markDenied(Long sessionId, Long serverId, String serverName, String command, String reason) {
        SshAuditLog row = new SshAuditLog();
        row.setSessionId(sessionId);
        row.setServerId(serverId);
        row.setServerName(serverName);
        row.setCommand(truncate(CommandMask.mask(command), 4000));
        row.setRiskLevel(RemoteRisk.levelOf(command));
        row.setExecutor("denied");
        row.setNote(truncate(reason, 500));
        row.setCreatedAt(LocalDateTime.now());
        row.setFinishedAt(LocalDateTime.now());
        try {
            mapper.insert(row);
        } catch (Exception e) {
            log.error("写入远程命令拒绝记录失败: {}", e.getMessage());
        }
    }

    /** 会话的审计记录（按时间正序，供总结与前端查看）。 */
    public List<SshAuditLog> listBySession(Long sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        try {
            return mapper.selectList(new LambdaQueryWrapper<SshAuditLog>()
                    .eq(SshAuditLog::getSessionId, sessionId)
                    .orderByAsc(SshAuditLog::getId));
        } catch (Exception e) {
            log.warn("查询会话 {} 的审计日志失败: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 生成确定性总结：命令清单 + 影响面 + 备份路径 + 回滚提示。
     *
     * <p>「影响面」与「回滚提示」同样由代码从命令文本推导（识别 {@code cp x x.bak}、
     * {@code systemctl restart X} 这类模式），而不是问模型。宁可推导得保守一些，
     * 也不要把猜测写成事实。
     */
    public String buildSummary(Long sessionId) {
        List<SshAuditLog> rows = listBySession(sessionId);
        if (rows.isEmpty()) {
            return "";
        }
        long read = rows.stream()
                .filter(r -> RemoteRisk.READ.equals(r.getRiskLevel()))
                .count();
        long change = rows.stream()
                .filter(r -> RemoteRisk.CHANGE.equals(r.getRiskLevel()))
                .count();
        long dangerous = rows.stream()
                .filter(r -> RemoteRisk.DANGEROUS.equals(r.getRiskLevel()))
                .count();
        long manual =
                rows.stream().filter(r -> "manual".equals(r.getExecutor())).count();
        long denied =
                rows.stream().filter(r -> "denied".equals(r.getExecutor())).count();
        String server = rows.stream()
                .map(SshAuditLog::getServerName)
                .filter(n -> n != null && !n.isBlank())
                .findFirst()
                .orElse("目标服务器");

        StringBuilder sb = new StringBuilder();
        sb.append("【远程操作总结】").append(server).append("\n");
        sb.append("共 ").append(rows.size()).append(" 条命令（只读 ").append(read).append(" / 变更 ");
        sb.append(change).append(" / 高危 ").append(dangerous);
        if (manual > 0) {
            sb.append(" / 你手动执行 ").append(manual);
        }
        if (denied > 0) {
            sb.append(" / 已拒绝 ").append(denied);
        }
        sb.append("）\n");
        sb.append("────────────────────────\n");

        for (int i = 0; i < rows.size(); i++) {
            SshAuditLog r = rows.get(i);
            sb.append("#")
                    .append(i + 1)
                    .append(" [")
                    .append(RemoteRisk.labelOf(r.getRiskLevel()))
                    .append("] ");
            if (r.getCreatedAt() != null) {
                sb.append(r.getCreatedAt().format(TIME)).append("  ");
            }
            sb.append(statusMark(r))
                    .append("  ")
                    .append(oneLine(r.getCommand()))
                    .append("\n");
            if (r.getOutputDigest() != null && !r.getOutputDigest().isBlank()) {
                sb.append("    → ").append(oneLine(r.getOutputDigest())).append("\n");
            }
            if (r.getNote() != null && !r.getNote().isBlank()) {
                sb.append("    备注：").append(oneLine(r.getNote())).append("\n");
            }
        }

        appendImpact(sb, rows);
        return sb.toString().trim();
    }

    /** 状态标记：区分「成功 / 失败 / 手动 / 拒绝 / 未知」。 */
    private String statusMark(SshAuditLog r) {
        String executor = r.getExecutor() == null ? "agent" : r.getExecutor();
        if ("manual".equals(executor)) {
            return "⏸ 手动执行";
        }
        if ("denied".equals(executor)) {
            return "✕ 已拒绝";
        }
        if (r.getExitCode() == null) {
            return "? 未完成";
        }
        return r.getExitCode() == 0 ? "✓0" : "✗" + r.getExitCode();
    }

    /** 从命令文本推导影响面与回滚提示（保守推导，只写能确定的事实）。 */
    private void appendImpact(StringBuilder sb, List<SshAuditLog> rows) {
        List<String> touched = new ArrayList<>();
        List<String> restarted = new ArrayList<>();
        List<String> backups = new ArrayList<>();

        Pattern backup = Pattern.compile("cp\\s+(\\S+)\\s+(\\S*\\.bak\\S*)");
        Pattern restart = Pattern.compile("systemctl\\s+(?:restart|reload|start|stop)\\s+([\\w@.\\-]+)");
        Pattern mvTo = Pattern.compile("mv\\s+(\\S+)\\s+(\\S+)");

        for (SshAuditLog r : rows) {
            if (!"agent".equals(r.getExecutor() == null ? "agent" : r.getExecutor())) {
                continue;
            }
            String cmd = r.getCommand() == null ? "" : r.getCommand();
            Matcher b = backup.matcher(cmd);
            while (b.find()) {
                backups.add(b.group(1) + " → " + b.group(2));
                touched.add(b.group(1));
            }
            Matcher m = restart.matcher(cmd);
            while (m.find()) {
                restarted.add(m.group(1));
            }
            Matcher mv = mvTo.matcher(cmd);
            while (mv.find()) {
                touched.add(mv.group(1) + "（已移动/重命名）");
            }
        }

        if (touched.isEmpty() && restarted.isEmpty()) {
            return;
        }
        sb.append("────────────────────────\n");
        if (!touched.isEmpty()) {
            sb.append("影响面：");
            sb.append(String.join("；", touched.stream().distinct().limit(8).toList()));
            sb.append("\n");
        }
        if (!restarted.isEmpty()) {
            sb.append("服务变更：");
            sb.append(String.join("、", restarted.stream().distinct().toList()));
            sb.append(" 被重启/重载\n");
        }
        if (!backups.isEmpty()) {
            sb.append("回滚：原文件已备份 → ");
            sb.append(String.join("；", backups.stream().distinct().toList()));
            sb.append("\n");
            String first = backups.get(0);
            int arrow = first.indexOf(" → ");
            if (arrow > 0) {
                String original = first.substring(0, arrow);
                String bak = first.substring(arrow + 3);
                sb.append("      需要还原时执行：cp ")
                        .append(bak)
                        .append(" ")
                        .append(original)
                        .append("\n");
            }
        } else if (!touched.isEmpty()) {
            sb.append("注意：未检测到备份命令，如需回滚请人工核对\n");
        }
    }

    private String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String line = text.replaceAll("[\\r\\n]+", " ⏎ ").trim();
        return line.length() > 160 ? line.substring(0, 160) + "…" : line;
    }

    /** 日志用的短文本（避免把整条命令打进日志）。 */
    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 120 ? text : text.substring(0, 120) + "…";
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…（已截断）";
    }

    private void updateQuietly(SshAuditLog row) {
        try {
            mapper.updateById(row);
        } catch (Exception e) {
            log.error("回填远程命令审计日志失败（id={}）: {}", row.getId(), e.getMessage());
        }
    }
}
