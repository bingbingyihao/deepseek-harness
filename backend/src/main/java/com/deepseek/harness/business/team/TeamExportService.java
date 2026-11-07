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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 项目群导出：把群聊记录、任务清单、产物清单写成一份可离线查阅的归档包。
 *
 * <p>满足「封存该会话后导出给用户，方便后续查阅」这条需求。导出内容是<b>给人看的</b>，
 * 因此聊天记录用 markdown 而不是 JSON：用户拿到 zip 双击就能读，不需要写代码解析。
 * 同时附一份 {@code group.json} 保留机器可读的全量结构，便于日后导入或二次处理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamExportService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final TeamMessageService messageService;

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
            writeEntry(zip, root + "/README.md", readme(group, members, messages, tasks, artifacts));
            writeEntry(zip, root + "/chat.md", chatMarkdown(messages, artifacts));
            writeEntry(zip, root + "/tasks.md", tasksMarkdown(tasks));
            writeEntry(zip, root + "/artifacts.md", artifactsMarkdown(artifacts));
            writeEntry(zip, root + "/group.json", json(group, members, messages, tasks, artifacts));
            // 产物正文单独落文件：用户能直接打开，不必在 markdown 里翻
            Path shared = null;
            try {
                shared = Path.of(group.getRootPath() == null ? "" : group.getRootPath())
                        .resolve(TeamWorkspaceService.SHARED_DIR);
            } catch (Exception e) {
                log.debug("解析项目群 {} 的共享区路径失败: {}", group.getId(), e.getMessage());
            }
            if (shared != null && Files.isDirectory(shared)) {
                writeSharedFiles(zip, root + "/shared/", shared);
            }
        }
    }

    /** README：一页看懂这个群是什么项目、走到了哪、都有谁、产出了什么。 */
    private String readme(
            TeamGroup group,
            List<TeamMember> members,
            List<TeamMessage> messages,
            List<TeamTask> tasks,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(text(group.getTitle(), "未命名项目")).append("\n\n");
        sb.append("- 群标识：").append(group.getUuid()).append('\n');
        sb.append("- 状态：")
                .append(TeamGroupService.STATUS_ARCHIVED.equals(group.getStatus()) ? "已封存" : "进行中")
                .append('\n');
        sb.append("- 当前阶段：")
                .append(TeamMessageService.stageLabel(group.getCurrentStage()))
                .append('\n');
        sb.append("- 创建时间：")
                .append(group.getCreatedAt() == null ? "" : TS.format(group.getCreatedAt()))
                .append('\n');
        if (group.getGoal() != null && !group.getGoal().isBlank()) {
            sb.append("- 项目目标：").append(group.getGoal().trim()).append('\n');
        }
        sb.append('\n').append("## 统计\n\n");
        sb.append("- 群消息：").append(messages.size()).append(" 条\n");
        sb.append("- 派活任务：").append(tasks.size()).append(" 个\n");
        sb.append("- 交付产物：").append(artifacts.size()).append(" 份\n");
        sb.append('\n').append("## 团队\n\n");
        sb.append("| 角色 | 职责 | 权限 |\n| --- | --- | --- |\n");
        for (TeamMember m : members) {
            sb.append("| ")
                    .append(text(m.getDisplayName(), m.getRoleKey()))
                    .append(" | ")
                    .append(dutyOf(m))
                    .append(" | ")
                    .append(text(m.getPermission(), "默认"))
                    .append(" |\n");
        }
        sb.append("\n## 包含文件\n\n");
        sb.append("- `chat.md`：完整群聊记录（按时间顺序）\n");
        sb.append("- `tasks.md`：派活任务清单与结论\n");
        sb.append("- `artifacts.md`：交付产物清单\n");
        sb.append("- `shared/`：各环节交付的文件实体\n");
        sb.append("- `group.json`：机器可读的全量结构\n");
        return sb.toString();
    }

    /** 群聊记录（markdown）：这就是「导出给用户方便后续查阅」的主体。 */
    private String chatMarkdown(List<TeamMessage> messages, List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder("# 群聊记录\n\n");
        if (messages.isEmpty()) {
            sb.append("（暂无消息）\n");
            return sb.toString();
        }
        // 按任务 id 建产物索引：消息上挂 taskId，导出时才能把「这条回复产出了哪些文件」标出来
        Map<Long, List<TeamArtifact>> byTask = new java.util.HashMap<>();
        for (TeamArtifact artifact : artifacts) {
            if (artifact.getTaskId() != null) {
                byTask.computeIfAbsent(artifact.getTaskId(), k -> new ArrayList<>())
                        .add(artifact);
            }
        }
        for (TeamMessage m : messages) {
            String time = m.getCreatedAt() == null ? "" : TS.format(m.getCreatedAt());
            sb.append("## ").append(speakerOf(m)).append("　").append(time).append("\n\n");
            sb.append(text(m.getContent(), "")).append("\n\n");
            List<TeamArtifact> attached =
                    m.getTaskId() == null ? List.of() : byTask.getOrDefault(m.getTaskId(), List.of());
            if (!attached.isEmpty()) {
                sb.append("> 产出文件：");
                sb.append(String.join(
                        "、", attached.stream().map(a -> "`" + a.getName() + "`").toList()));
                sb.append("\n\n");
            }
            sb.append("---\n\n");
        }
        return sb.toString();
    }

    /** 任务清单。 */
    private String tasksMarkdown(List<TeamTask> tasks) {
        StringBuilder sb = new StringBuilder("# 派活任务\n\n");
        if (tasks.isEmpty()) {
            sb.append("（暂无任务）\n");
            return sb.toString();
        }
        sb.append("| # | 轮次 | 角色 | 阶段 | 状态 | 耗时 |\n| --- | --- | --- | --- | --- | --- |\n");
        for (TeamTask t : tasks) {
            sb.append("| ")
                    .append(t.getId())
                    .append(" | ")
                    .append(t.getRound())
                    .append(" | ")
                    .append(t.getRoleKey())
                    .append(" | ")
                    .append(TeamMessageService.stageLabel(t.getStage()))
                    .append(" | ")
                    .append(t.getStatus())
                    .append(" | ")
                    .append(t.getDurationMs() == null ? "" : t.getDurationMs() + "ms")
                    .append(" |\n");
        }
        sb.append('\n');
        for (TeamTask t : tasks) {
            sb.append("## 任务 ")
                    .append(t.getId())
                    .append("（")
                    .append(t.getRoleKey())
                    .append("）\n\n");
            sb.append("**指令**\n\n").append(text(t.getInstruction(), "")).append("\n\n");
            if (t.getSummary() != null && !t.getSummary().isBlank()) {
                sb.append("**结论**\n\n").append(t.getSummary()).append("\n\n");
            }
            if (t.getError() != null && !t.getError().isBlank()) {
                sb.append("**失败原因**：").append(t.getError()).append("\n\n");
            }
            sb.append("---\n\n");
        }
        return sb.toString();
    }

    /** 产物清单。 */
    private String artifactsMarkdown(List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder("# 交付产物\n\n");
        if (artifacts.isEmpty()) {
            sb.append("（暂无产物）\n");
            return sb.toString();
        }
        sb.append("| 文件名 | 产出角色 | 大小 | 任务 |\n| --- | --- | --- | --- |\n");
        for (TeamArtifact a : artifacts) {
            sb.append("| ")
                    .append(a.getName())
                    .append(" | ")
                    .append(text(a.getRoleKey(), ""))
                    .append(" | ")
                    .append(formatSize(a.getSizeBytes()))
                    .append(" | ")
                    .append(a.getTaskId() == null ? "" : String.valueOf(a.getTaskId()))
                    .append(" |\n");
        }
        return sb.toString();
    }

    /** 机器可读的全量结构（便于日后导入或二次处理）。 */
    private String json(
            TeamGroup group,
            List<TeamMember> members,
            List<TeamMessage> messages,
            List<TeamTask> tasks,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"group\": {")
                .append("\"uuid\": \"")
                .append(esc(group.getUuid()))
                .append("\", ")
                .append("\"title\": \"")
                .append(esc(group.getTitle()))
                .append("\", ")
                .append("\"goal\": \"")
                .append(esc(group.getGoal()))
                .append("\", ")
                .append("\"status\": \"")
                .append(esc(group.getStatus()))
                .append("\", ")
                .append("\"stage\": \"")
                .append(esc(group.getCurrentStage()))
                .append("\"},\n");
        sb.append("  \"members\": [");
        for (int i = 0; i < members.size(); i++) {
            TeamMember m = members.get(i);
            sb.append(i == 0 ? "" : ", ")
                    .append("{\"roleKey\": \"")
                    .append(esc(m.getRoleKey()))
                    .append("\", \"displayName\": \"")
                    .append(esc(m.getDisplayName()))
                    .append("\", \"permission\": \"")
                    .append(esc(m.getPermission()))
                    .append("\"}");
        }
        sb.append("],\n");
        sb.append("  \"messages\": [");
        for (int i = 0; i < messages.size(); i++) {
            TeamMessage m = messages.get(i);
            sb.append(i == 0 ? "" : ", ")
                    .append("{\"role\": \"")
                    .append(esc(m.getRole()))
                    .append("\", \"sender\": \"")
                    .append(esc(m.getSenderName()))
                    .append("\", \"at\": \"")
                    .append(m.getCreatedAt() == null ? "" : TS.format(m.getCreatedAt()))
                    .append("\", \"content\": \"")
                    .append(esc(m.getContent()))
                    .append("\"}");
        }
        sb.append("],\n");
        sb.append("  \"tasks\": [");
        for (int i = 0; i < tasks.size(); i++) {
            TeamTask t = tasks.get(i);
            sb.append(i == 0 ? "" : ", ")
                    .append("{\"id\": ")
                    .append(t.getId())
                    .append(", \"round\": ")
                    .append(t.getRound())
                    .append(", \"roleKey\": \"")
                    .append(esc(t.getRoleKey()))
                    .append("\", \"status\": \"")
                    .append(esc(t.getStatus()))
                    .append("\", \"stage\": \"")
                    .append(esc(t.getStage()))
                    .append("\"}");
        }
        sb.append("],\n");
        sb.append("  \"artifacts\": [");
        for (int i = 0; i < artifacts.size(); i++) {
            TeamArtifact a = artifacts.get(i);
            sb.append(i == 0 ? "" : ", ")
                    .append("{\"name\": \"")
                    .append(esc(a.getName()))
                    .append("\", \"path\": \"")
                    .append(esc(a.getPath()))
                    .append("\", \"roleKey\": \"")
                    .append(esc(a.getRoleKey()))
                    .append("\"}");
        }
        sb.append("]\n}\n");
        return sb.toString();
    }

    /** 把共享区里的实际文件打进包（跳过噪音目录与超大文件）。 */
    private void writeSharedFiles(ZipOutputStream zip, String prefix, Path shared) throws IOException {
        try (java.util.stream.Stream<Path> walk = Files.walk(shared, 4)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                Path rel = shared.relativize(file);
                String name = rel.toString().replace('\\', '/');
                if (name.contains("node_modules/") || name.contains("/target/") || name.contains("/.git/")) {
                    continue;
                }
                long size;
                try {
                    size = Files.size(file);
                } catch (IOException e) {
                    continue;
                }
                // 单个文件上限 8MB：导出包是给人下载的，塞进大二进制只会让它下载失败
                if (size > 8L * 1024 * 1024) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(prefix + name));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
    }

    private String speakerOf(TeamMessage m) {
        String role = m.getRole() == null ? "" : m.getRole();
        return switch (role) {
            case TeamMessage.ROLE_USER -> "用户";
            case TeamMessage.ROLE_MANAGER -> "项目经理";
            case TeamMessage.ROLE_AGENT -> m.getSenderName() == null
                            || m.getSenderName().isBlank()
                    ? messageService.roleDisplayName(m.getSenderRoleKey())
                    : m.getSenderName();
            default -> "系统";
        };
    }

    /** 成员的角色职责描述（导出 README 的团队表格用）。 */
    private String dutyOf(TeamMember member) {
        return TeamRoles.find(member.getRoleKey()).map(TeamRoles.Role::duty).orElse("");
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

    /** zip 条目名净化：去掉路径分隔符与控制字符，防止生成越界条目。 */
    private String safeName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /** JSON 字符串转义（自己实现，避免为导出再引入一层序列化分支）。 */
    private String esc(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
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
        return sb.toString();
    }

    private void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
