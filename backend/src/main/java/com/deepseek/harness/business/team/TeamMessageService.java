package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.TeamArtifactMapper;
import com.deepseek.harness.business.dao.TeamMessageMapper;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.team.TeamRoles.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 项目群消息服务：落库、读取、以及给 agent 拼上下文。
 *
 * <p>核心职责是<b>「把群聊变成 agent 能用的输入」</b>：agent 看不到整个群的历史，
 * 只能看到我们拼给它的那一段。拼装策略直接决定它能不能接上上下文，
 * 所以这里刻意做了「最近 N 条 + 产物清单」而不是全量灌入（见 {@link #buildAgentContext}）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamMessageService {

    /** 单条消息拼进上下文时的正文上限：超长的（比如一整份设计文档）只留头部与尾部。 */
    private static final int MAX_CONTEXT_MESSAGE_CHARS = 4000;

    /** 产物清单里最多列多少条（再多也没有参考价值，反而挤占上下文）。 */
    private static final int MAX_ARTIFACT_LIST = 30;

    /** 文本产物入库的正文上限（超过只留文件，不存正文，避免把 MEDIUMTEXT 撑爆）。 */
    private static final int MAX_ARTIFACT_CONTENT_CHARS = 200_000;

    private final TeamMessageMapper messageMapper;
    private final TeamArtifactMapper artifactMapper;
    private final HarnessProperties props;
    private final ObjectMapper objectMapper;

    /** 群消息列表（按时间正序，全量）。 */
    public List<TeamMessage> list(Long groupId) {
        return messageMapper.selectList(new LambdaQueryWrapper<TeamMessage>()
                .eq(TeamMessage::getGroupId, groupId)
                .orderByAsc(TeamMessage::getId));
    }

    /**
     * 群消息列表（只取最近 limit 条，用于超大群的增量加载）。
     *
     * <p>LIMIT 只能拼字符串（MyBatis-Plus 的 {@code last} 不支持占位符），因此这里先把入参
     * <b>夹成 1~1000 的整数</b>再拼接：拼接的是 {@code int} 的十进制表示，不含任何外部字符串，
     * 不存在注入面。（安全扫描器会把「LIMIT + 拼串」报成疑似注入，这里是显式说明的误报。）
     */
    public List<TeamMessage> listRecent(Long groupId, int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 1000);
        List<TeamMessage> desc = messageMapper.selectList(new LambdaQueryWrapper<TeamMessage>()
                .eq(TeamMessage::getGroupId, groupId)
                .orderByDesc(TeamMessage::getId)
                .last("LIMIT " + safeLimit));
        List<TeamMessage> asc = new ArrayList<>(desc);
        java.util.Collections.reverse(asc);
        return asc;
    }

    /** 落一条用户消息。 */
    public TeamMessage saveUser(Long groupId, String content) {
        return save(groupId, TeamMessage.ROLE_USER, null, "用户", content, null, null);
    }

    /** 落一条项目经理（核心 agent）消息。 */
    public TeamMessage saveManager(Long groupId, String content, Map<String, Object> meta) {
        return save(groupId, TeamMessage.ROLE_MANAGER, TeamRoles.MANAGER, "项目经理", content, null, meta);
    }

    /** 落一条角色 agent 的成果消息。 */
    public TeamMessage saveAgent(
            Long groupId, String roleKey, String senderName, String content, Long taskId, Map<String, Object> meta) {
        return save(groupId, TeamMessage.ROLE_AGENT, roleKey, senderName, content, taskId, meta);
    }

    /** 落一条系统事件（建群、封存、错误等）。 */
    public TeamMessage saveSystem(Long groupId, String content) {
        return save(groupId, TeamMessage.ROLE_SYSTEM, null, "系统", content, null, null);
    }

    /** 统一落库入口（meta 序列化为 JSON 字符串）。 */
    public TeamMessage save(
            Long groupId,
            String role,
            String senderRoleKey,
            String senderName,
            String content,
            Long taskId,
            Map<String, Object> meta) {
        TeamMessage message = new TeamMessage();
        message.setGroupId(groupId);
        message.setRole(role);
        message.setSenderRoleKey(senderRoleKey);
        message.setSenderName(senderName);
        message.setContent(content == null ? "" : content);
        message.setTaskId(taskId);
        message.setMeta(meta == null ? null : writeJson(meta));
        message.setCreatedAt(LocalDateTime.now());
        messageMapper.insert(message);
        return message;
    }

    /**
     * 拼给某个 agent 的完整输入。
     *
     * <p>结构：项目目标 → 最近若干条群消息 → 共享区产物清单 → 本次任务。
     * <b>不灌全量历史</b>：长项目几万字全塞进去既贵，也会让 agent 分不清哪些是它该干的；
     * 「最近 N 条 + 产物清单」已足够它接上上下文，需要细看的东西它可以自己去读文件。
     *
     * @param group 群（取目标与阶段）
     * @param role 本次干活的角色
     * @param instruction 核心 agent 生成的任务指令
     * @param recentMessages 最近的群消息（已按时间正序）
     * @param artifacts 共享区已有产物（供它参考/复用）
     */
    public String buildAgentContext(
            com.deepseek.harness.business.pojo.entity.TeamGroup group,
            Role role,
            String instruction,
            List<TeamMessage> recentMessages,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("【项目群】")
                .append(StringUtils.hasText(group.getTitle()) ? group.getTitle() : "未命名项目")
                .append('\n');
        if (StringUtils.hasText(group.getGoal())) {
            sb.append("【项目目标】").append(group.getGoal()).append('\n');
        }
        sb.append("【当前阶段】").append(stageLabel(group.getCurrentStage())).append('\n');
        sb.append("【你的角色】")
                .append(role.displayName())
                .append("（")
                .append(role.duty())
                .append("）\n");
        sb.append("【你的工作目录】就是本次会话的工作区。请只在这里面操作与产出文件。\n\n");

        appendMessages(sb, recentMessages);
        appendArtifacts(sb, artifacts);

        sb.append("\n========== 本次任务 ==========\n");
        sb.append(instruction == null ? "" : instruction.trim()).append('\n');
        sb.append("\n请按你角色约定的格式输出结论。产出文件时写进你的工作目录，并明确列出产出的文件相对路径。\n");
        return sb.toString();
    }

    /** 拼「最近群消息」段。 */
    private void appendMessages(StringBuilder sb, List<TeamMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            sb.append("========== 群聊记录 ==========\n（这是本群第一条消息）\n");
            return;
        }
        int keep = Math.max(1, props.getTeamContextMessages());
        int from = Math.max(0, messages.size() - keep);
        sb.append("========== 群聊记录（最近 ").append(messages.size() - from).append(" 条");
        if (from > 0) {
            sb.append("，更早的 ").append(from).append(" 条已省略");
        }
        sb.append("） ==========\n");
        for (int i = from; i < messages.size(); i++) {
            TeamMessage m = messages.get(i);
            sb.append('[').append(speakerLabel(m)).append("] ");
            sb.append(clip(m.getContent()));
            sb.append('\n');
        }
    }

    /** 拼「共享区产物」段。 */
    private void appendArtifacts(StringBuilder sb, List<TeamArtifact> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return;
        }
        sb.append("\n========== 已有交付物（共享区） ==========\n");
        int limit = Math.min(artifacts.size(), MAX_ARTIFACT_LIST);
        for (int i = 0; i < limit; i++) {
            TeamArtifact a = artifacts.get(i);
            sb.append("- ").append(a.getName());
            if (StringUtils.hasText(a.getRoleKey())) {
                sb.append("（由 ").append(roleDisplayName(a.getRoleKey())).append(" 产出）");
            }
            sb.append('\n');
        }
        if (artifacts.size() > limit) {
            sb.append("- …另有 ").append(artifacts.size() - limit).append(" 份文件未列出\n");
        }
        sb.append("这些文件在共享区，你可以在自己的目录里重新生成同类文件；需要引用时请说明文件名。\n");
    }

    /** 消息正文超长时保留头尾，中间标注省略（避免一整份设计文档挤爆上下文）。 */
    private String clip(String content) {
        if (content == null) {
            return "";
        }
        String text = content.trim();
        if (text.length() <= MAX_CONTEXT_MESSAGE_CHARS) {
            return text;
        }
        int head = MAX_CONTEXT_MESSAGE_CHARS * 2 / 3;
        int tail = MAX_CONTEXT_MESSAGE_CHARS - head - 40;
        return text.substring(0, head)
                + "\n…（消息过长，中间省略 "
                + (text.length() - head - tail)
                + " 字）…\n"
                + text.substring(text.length() - tail);
    }

    /** 发言人的展示标签：用户 / 项目经理 / 某角色 / 系统。 */
    private String speakerLabel(TeamMessage m) {
        String role = m.getRole() == null ? "" : m.getRole();
        return switch (role) {
            case TeamMessage.ROLE_USER -> "用户";
            case TeamMessage.ROLE_MANAGER -> "项目经理";
            case TeamMessage.ROLE_AGENT -> StringUtils.hasText(m.getSenderName())
                    ? m.getSenderName()
                    : roleDisplayName(m.getSenderRoleKey());
            default -> "系统";
        };
    }

    /** 角色展示名（未知角色回退为 roleKey 本身，避免出现空白）。 */
    public String roleDisplayName(String roleKey) {
        return TeamRoles.find(roleKey).map(Role::displayName).orElse(roleKey == null ? "未知角色" : roleKey);
    }

    /** 阶段的中文标签（前端与上下文共用一套说法，避免两处叫法不一致）。 */
    public static String stageLabel(String stage) {
        if (stage == null) {
            return "需求收集";
        }
        return switch (stage.trim()) {
            case TeamRoles.STAGE_REQUIREMENT -> "需求收集与分析";
            case TeamRoles.STAGE_DESIGN -> "技术设计";
            case TeamRoles.STAGE_CODE -> "编码实现";
            case TeamRoles.STAGE_TEST -> "测试验证";
            case TeamRoles.STAGE_DEPLOY -> "部署上线";
            case TeamRoles.STAGE_ACCEPT -> "验收交付";
            case TeamRoles.STAGE_DONE -> "已完成";
            default -> stage;
        };
    }

    /** 群内用户消息条数（= 已进行的迭代轮次）。 */
    public Long countUserMessages(Long groupId) {
        return messageMapper.selectCount(new LambdaQueryWrapper<TeamMessage>()
                .eq(TeamMessage::getGroupId, groupId)
                .eq(TeamMessage::getRole, TeamMessage.ROLE_USER));
    }

    /** 群的产物列表（按产出顺序）。 */
    public List<TeamArtifact> artifacts(Long groupId) {
        return artifactMapper.selectList(new LambdaQueryWrapper<TeamArtifact>()
                .eq(TeamArtifact::getGroupId, groupId)
                .orderByAsc(TeamArtifact::getId));
    }

    /** 某任务的产物列表。 */
    public List<TeamArtifact> artifactsOfTask(Long groupId, Long taskId) {
        return artifactMapper.selectList(new LambdaQueryWrapper<TeamArtifact>()
                .eq(TeamArtifact::getGroupId, groupId)
                .eq(TeamArtifact::getTaskId, taskId)
                .orderByAsc(TeamArtifact::getId));
    }

    /**
     * 把 agent 沙箱里的产物登记下来，并复制一份到群共享区。
     *
     * <p><b>为什么要复制</b>：沙箱是 agent 的私有工作区，用户看不见，且随群删除会被清理。
     * 交付物必须能被后续环节的 agent 与用户读取，所以统一复制到 {@code shared/} 并落库登记。
     *
     * <p><b>路径安全</b>：只有「按沙箱根解析后仍位于沙箱内」的相对路径才会被接受，
     * 越界（如 {@code ../other-role/secret}）直接跳过。产物路径来自 agent 输出，属于不可信输入。
     *
     * @return 实际登记成功的产物条数
     */
    public int collectArtifacts(
            Long groupId, TeamMember member, Long taskId, Path sandbox, Path sharedDir, List<String> relativePaths) {
        if (relativePaths == null || relativePaths.isEmpty() || sandbox == null || sharedDir == null) {
            return 0;
        }
        int saved = 0;
        for (String raw : relativePaths) {
            if (!StringUtils.hasText(raw)) {
                continue;
            }
            String rel = raw.trim().replace('\\', '/');
            // 去掉可能的引号/反引号（模型有时会把路径写在 markdown 代码标记里）
            rel = rel.replace("`", "").replace("\"", "").trim();
            if (rel.startsWith("./")) {
                rel = rel.substring(2);
            }
            Path source = resolveInside(sandbox, rel);
            if (source == null) {
                log.warn("角色 {} 声明的产物路径越界，已跳过: {}", member.getRoleKey(), raw);
                continue;
            }
            if (!Files.isRegularFile(source)) {
                log.debug("角色 {} 声明的产物不存在或不是文件，已跳过: {}", member.getRoleKey(), rel);
                continue;
            }
            try {
                long size = Files.size(source);
                String sharedRel = member.getRoleKey() + "-" + fileNameOf(source);
                Path target = resolveInside(sharedDir, sharedRel);
                if (target == null) {
                    continue;
                }
                Files.createDirectories(target.getParent());
                Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                TeamArtifact artifact = new TeamArtifact();
                artifact.setGroupId(groupId);
                artifact.setTaskId(taskId);
                artifact.setRoleKey(member.getRoleKey());
                artifact.setName(fileNameOf(source));
                artifact.setPath(rel);
                artifact.setSharedPath(sharedRel.replace('\\', '/'));
                artifact.setSizeBytes(size);
                artifact.setContent(readTextIfSmall(source, size));
                artifact.setCreatedAt(LocalDateTime.now());
                artifactMapper.insert(artifact);
                saved++;
            } catch (Exception e) {
                log.warn("登记产物 {} 失败: {}", rel, e.getMessage());
            }
        }
        if (saved > 0) {
            log.info("任务 {} 登记产物 {} 份", taskId, saved);
        }
        return saved;
    }

    /** 把相对路径安全解析到 base 之内；越界、含 .. 逃逸时返回 null（fail-closed）。 */
    private Path resolveInside(Path base, String relative) {
        try {
            Path baseAbs = base.toAbsolutePath().normalize();
            Path target = baseAbs.resolve(relative).normalize();
            if (!target.startsWith(baseAbs) || target.equals(baseAbs)) {
                return null;
            }
            return target;
        } catch (Exception e) {
            return null;
        }
    }

    /** 取文件名（含扩展名）。 */
    private String fileNameOf(Path path) {
        Path name = path.getFileName();
        return name == null ? "artifact" : name.toString();
    }

    /**
     * 读文本产物正文入库（供前端预览，不用每次都去磁盘）。
     *
     * <p>三处限制：只读不太大的文件、明显二进制的（含 NUL 字节）不读、读出后仍按字符上限截断。
     * 目的是别让一份大二进制把 {@code MEDIUMTEXT} 撑爆、把接口响应拖成几 MB。
     */
    private String readTextIfSmall(Path file, long size) {
        if (size <= 0 || size > 2_000_000) {
            return null;
        }
        try {
            byte[] raw = Files.readAllBytes(file);
            int probe = Math.min(raw.length, 8000);
            for (int i = 0; i < probe; i++) {
                if (raw[i] == 0) {
                    return null;
                }
            }
            String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            if (text.length() > MAX_ARTIFACT_CONTENT_CHARS) {
                return text.substring(0, MAX_ARTIFACT_CONTENT_CHARS) + "\n…（内容过长，已截断）";
            }
            return text;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取单个产物（校验属于该群，避免跨群越权读取）。 */
    public TeamArtifact requireArtifact(Long groupId, Long artifactId) {
        TeamArtifact artifact = artifactMapper.selectById(artifactId);
        if (artifact == null || !groupId.equals(artifact.getGroupId())) {
            throw new com.deepseek.harness.common.BizException(404, "产物不存在");
        }
        return artifact;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("序列化群消息 meta 失败: {}", e.getMessage());
            return null;
        }
    }

    /** 消息视图（供接口返回；meta 解析为对象）。 */
    public Map<String, Object> toView(TeamMessage message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", message.getId());
        item.put("role", message.getRole());
        item.put("senderRoleKey", message.getSenderRoleKey());
        item.put("senderName", message.getSenderName());
        item.put("content", message.getContent());
        item.put("taskId", message.getTaskId());
        item.put("meta", parseJson(message.getMeta()));
        item.put("createdAt", message.getCreatedAt());
        return item;
    }

    private Object parseJson(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }
}
