package com.deepseek.harness.business.team;

import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 群导出：把聊记录、任务清单、产物清单与工作目录里的文件打成一份可离线查阅的归档包。
 *
 * <p>导出内容是<b>给人看的</b>，因此聊天记录用 markdown 而不是 JSON：用户拿到 zip 双击就能读。
 * 同时附一份 {@code group.json} 保留机器可读的结构，便于日后二次处理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamExportService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final TeamGroupService groupService;

    /**
     * 把群记录写入 zip 流。
     *
     * @param group 群
     * @param members 成员
     * @param messages 群消息（按时间正序）
     * @param tasks 任务清单
     * @param artifacts 产物清单
     * @param out 输出流（由 controller 接 HttpResponse）
     */
    public void export(
            TeamGroup group,
            List<TeamMember> members,
            List<TeamMessage> messages,
            List<TeamTask> tasks,
            List<TeamArtifact> artifacts,
            OutputStream out)
            throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            String root = safeName(String.format("team-%s", group.getUuid()));
            TeamPlan.Plan plan = groupService.planOf(group);
            writeEntry(zip, root + "/README.md", readme(group, plan, members, messages, tasks, artifacts));
            writeEntry(zip, root + "/chat.md", chatMarkdown(messages, members));
            writeEntry(zip, root + "/tasks.md", tasksMarkdown(tasks, members));
            writeEntry(zip, root + "/artifacts.md", artifactsMarkdown(artifacts, members));
            writeEntry(zip, root + "/group.json", json(group, plan, members, messages, tasks, artifacts));
            // 工作目录里的文件全部打进 zip：用户能直接拿到成品，不必在 markdown 里翻
            Path dir = null;
            try {
                dir = Path.of(StringUtils.hasText(group.getRootPath()) ? group.getRootPath() : "");
            } catch (Exception e) {
                log.debug("解析群 {} 的工作目录失败: {}", group.getId(), e.getMessage());
            }
            if (dir != null && Files.isDirectory(dir)) {
                writeWorkspaceFiles(zip, root + "/files/", dir);
            }
        }
    }

    /** README：一页看懂这个群在做什么、走到哪、都有谁、产出了什么。 */
    private String readme(
            TeamGroup group,
            TeamPlan.Plan plan,
            List<TeamMember> members,
            List<TeamMessage> messages,
            List<TeamTask> tasks,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(text(group.getTitle(), "未命名任务")).append("\n\n");
        sb.append("- 群标识：").append(group.getUuid()).append('\n');
        sb.append("- 状态：")
                .append(TeamGroupService.STATUS_ARCHIVED.equals(group.getStatus()) ? "已封存" : "进行中")
                .append('\n');
        sb.append("- 创建时间：")
                .append(group.getCreatedAt() == null ? "" : TS.format(group.getCreatedAt()))
                .append('\n');
        if (StringUtils.hasText(group.getGoal())) {
            sb.append("- 目标：").append(group.getGoal().trim()).append('\n');
        }
        sb.append('\n').append("## 计划\n\n");
        sb.append(TeamPlanCodec.plainText(plan)).append('\n');
        sb.append('\n').append("## 统计\n\n");
        sb.append("- 群消息：").append(messages.size()).append(" 条\n");
        sb.append("- 派出去的活：").append(tasks.size()).append(" 件\n");
        sb.append("- 交付物：").append(artifacts.size()).append(" 份\n");
        sb.append('\n').append("## 组里的人\n\n");
        sb.append("| 称呼 | 职责 | 角色 |\n| --- | --- | --- |\n");
        for (TeamMember m : members) {
            sb.append("| ")
                    .append(text(m.getDisplayName(), m.getRoleKey()))
                    .append(" | ")
                    .append(text(m.getDuty(), "—"))
                    .append(" | ")
                    .append(m.isManager() ? "组长" : "帮手")
                    .append(" |\n");
        }
        sb.append("\n## 包含文件\n\n");
        sb.append("- `chat.md`：完整群聊记录（按时间顺序）\n");
        sb.append("- `tasks.md`：派出去的活与结论\n");
        sb.append("- `artifacts.md`：交付物清单\n");
        sb.append("- `files/`：工作目录里的文件实体\n");
        sb.append("- `group.json`：机器可读的结构\n");
        return sb.toString();
    }

    /** 聊天记录（markdown）：用户 / 组长 / 帮手 / 系统 / 计划。 */
    private String chatMarkdown(List<TeamMessage> messages, List<TeamMember> members) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 群聊记录\n\n");
        for (TeamMessage m : messages) {
            String who =
                    switch (m.getRole() == null ? "" : m.getRole()) {
                        case TeamMessage.ROLE_USER -> "用户";
                        case TeamMessage.ROLE_MANAGER -> "组长";
                        case TeamMessage.ROLE_PLAN -> "计划";
                        case TeamMessage.ROLE_AGENT -> text(
                                m.getSenderName(), memberName(members, m.getSenderRoleKey()));
                        default -> "系统";
                    };
            sb.append("### ").append(who);
            if (m.getCreatedAt() != null) {
                sb.append(" · ").append(TS.format(m.getCreatedAt()));
            }
            sb.append("\n\n").append(text(m.getContent(), "")).append("\n\n");
        }
        return sb.toString();
    }

    /** 任务清单（markdown）。 */
    private String tasksMarkdown(List<TeamTask> tasks, List<TeamMember> members) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 派出去的活\n\n");
        if (tasks.isEmpty()) {
            sb.append("（没有）\n");
            return sb.toString();
        }
        for (TeamTask t : tasks) {
            sb.append("## ").append(memberName(members, t.getRoleKey()));
            sb.append(" · ").append(statusText(t.getStatus())).append("\n\n");
            if (StringUtils.hasText(t.getMilestone())) {
                sb.append("- 服务于：").append(t.getMilestone()).append('\n');
            }
            if (t.getDurationMs() != null && t.getDurationMs() > 0) {
                sb.append("- 耗时：").append(t.getDurationMs() / 1000).append(" 秒\n");
            }
            sb.append("- 安排：").append(text(t.getInstruction(), "—")).append('\n');
            if (StringUtils.hasText(t.getError())) {
                sb.append("- 没做成：").append(t.getError()).append('\n');
            }
            if (StringUtils.hasText(t.getSummary())) {
                sb.append("\n**结论**\n\n").append(t.getSummary()).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 产物清单（markdown）。 */
    private String artifactsMarkdown(List<TeamArtifact> artifacts, List<TeamMember> members) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 交付物\n\n");
        if (artifacts.isEmpty()) {
            sb.append("（没有）\n");
            return sb.toString();
        }
        sb.append("| 文件 | 谁做的 | 大小 | 路径 |\n| --- | --- | --- | --- |\n");
        for (TeamArtifact a : artifacts) {
            sb.append("| ")
                    .append(text(a.getName(), "—"))
                    .append(" | ")
                    .append(memberName(members, a.getRoleKey()))
                    .append(" | ")
                    .append(formatSize(a.getSizeBytes()))
                    .append(" | `")
                    .append(text(a.getPath(), ""))
                    .append("` |\n");
        }
        sb.append("\n正文见 `files/` 目录下的同名文件。\n");
        return sb.toString();
    }

    /** 机器可读的结构（便于日后二次处理）。 */
    private String json(
            TeamGroup group,
            TeamPlan.Plan plan,
            List<TeamMember> members,
            List<TeamMessage> messages,
            List<TeamTask> tasks,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"group\": {\"uuid\": ")
                .append(quote(group.getUuid()))
                .append(", \"title\": ")
                .append(quote(group.getTitle()))
                .append(", \"goal\": ")
                .append(quote(group.getGoal()))
                .append(", \"status\": ")
                .append(quote(group.getStatus()))
                .append("},\n");

        sb.append("  \"plan\": {\"goal\": ").append(quote(plan.goal())).append(", \"milestones\": [");
        for (int i = 0; i < plan.milestones().size(); i++) {
            TeamPlan.Milestone m = plan.milestones().get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"title\": ")
                    .append(quote(m.title()))
                    .append(", \"status\": ")
                    .append(quote(m.status()))
                    .append('}');
        }
        sb.append("]},\n");

        sb.append("  \"members\": [");
        for (int i = 0; i < members.size(); i++) {
            TeamMember m = members.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"roleKey\": ")
                    .append(quote(m.getRoleKey()))
                    .append(", \"name\": ")
                    .append(quote(m.getDisplayName()))
                    .append(", \"kind\": ")
                    .append(quote(m.getRoleKind()))
                    .append(", \"duty\": ")
                    .append(quote(m.getDuty()))
                    .append('}');
        }
        sb.append("],\n");

        sb.append("  \"messages\": [");
        for (int i = 0; i < messages.size(); i++) {
            TeamMessage m = messages.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"role\": ")
                    .append(quote(m.getRole()))
                    .append(", \"sender\": ")
                    .append(quote(m.getSenderName()))
                    .append(", \"content\": ")
                    .append(quote(m.getContent()))
                    .append(", \"createdAt\": ")
                    .append(quote(m.getCreatedAt() == null ? "" : TS.format(m.getCreatedAt())))
                    .append('}');
        }
        sb.append("],\n");

        sb.append("  \"tasks\": [");
        for (int i = 0; i < tasks.size(); i++) {
            TeamTask t = tasks.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"roleKey\": ")
                    .append(quote(t.getRoleKey()))
                    .append(", \"milestone\": ")
                    .append(quote(t.getMilestone()))
                    .append(", \"status\": ")
                    .append(quote(t.getStatus()))
                    .append(", \"instruction\": ")
                    .append(quote(t.getInstruction()))
                    .append(", \"summary\": ")
                    .append(quote(t.getSummary()))
                    .append('}');
        }
        sb.append("],\n");

        sb.append("  \"artifacts\": [");
        for (int i = 0; i < artifacts.size(); i++) {
            TeamArtifact a = artifacts.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"name\": ")
                    .append(quote(a.getName()))
                    .append(", \"path\": ")
                    .append(quote(a.getPath()))
                    .append(", \"roleKey\": ")
                    .append(quote(a.getRoleKey()))
                    .append(", \"size\": ")
                    .append(a.getSizeBytes() == null ? 0 : a.getSizeBytes())
                    .append('}');
        }
        sb.append("]\n}\n");
        return sb.toString();
    }

    /**
     * 把工作目录里的文件打进 zip。
     *
     * <p>跳过依赖/构建目录（node_modules、target 等）：一份群导出不该动辄几百 MB，
     * 而那些目录里的东西对「事后查阅」毫无价值。
     */
    private void writeWorkspaceFiles(ZipOutputStream zip, String prefix, Path dir) {
        try (var stream = Files.walk(dir, 4)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .filter(p -> !isNoise(dir.relativize(p)))
                    .limit(500)
                    .toList();
            for (Path file : files) {
                try {
                    String rel = dir.relativize(file).toString().replace('\\', '/');
                    writeEntry(zip, prefix + rel, Files.readAllBytes(file));
                } catch (Exception e) {
                    log.debug("打包文件 {} 失败: {}", file, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("打包群工作目录 {} 失败: {}", dir, e.getMessage());
        }
    }

    /** 是否属于噪音目录/隐藏文件（不进导出包）。 */
    private boolean isNoise(Path rel) {
        for (Path part : rel) {
            String name = part.toString();
            if (name.startsWith(".")
                    || "node_modules".equals(name)
                    || "target".equals(name)
                    || "dist".equals(name)
                    || "build".equals(name)
                    || "__pycache__".equals(name)) {
                return true;
            }
        }
        return false;
    }

    private void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        writeEntry(zip, name, content.getBytes(StandardCharsets.UTF_8));
    }

    private void writeEntry(ZipOutputStream zip, String name, byte[] content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    /** 成员展示名（查不到时退回 roleKey）。 */
    private String memberName(List<TeamMember> members, String roleKey) {
        if (!StringUtils.hasText(roleKey)) {
            return "成员";
        }
        if (TeamRoles.MANAGER.equals(roleKey)) {
            return TeamRoles.MANAGER_ROLE.displayName();
        }
        for (TeamMember m : members) {
            if (roleKey.equals(m.getRoleKey())) {
                return text(m.getDisplayName(), roleKey);
            }
        }
        return roleKey;
    }

    private String statusText(String status) {
        return switch (status == null ? "" : status) {
            case TeamTask.STATUS_DONE -> "做完了";
            case TeamTask.STATUS_FAILED -> "没做成";
            case TeamTask.STATUS_CANCELLED -> "被取消";
            case TeamTask.STATUS_RUNNING -> "正在做";
            default -> "排着";
        };
    }

    private String formatSize(Long bytes) {
        if (bytes == null || bytes <= 0) {
            return "0 B";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private String text(String value, String fallback) {
        return StringUtils.hasText(value) ? value.trim() : fallback;
    }

    /** JSON 字符串转义（只处理控制字符与引号，足够序列化纯文本内容）。 */
    private String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** zip 内文件名净化：去掉路径分隔符与 Windows 非法字符。 */
    private String safeName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }
}
