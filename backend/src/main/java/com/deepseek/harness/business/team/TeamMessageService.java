package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.TeamArtifactMapper;
import com.deepseek.harness.business.dao.TeamMessageMapper;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.vo.PageVO;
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
 * 群消息服务：落库、读取、以及给成员拼上下文。
 *
 * <p>核心职责是<b>「把群聊变成成员能用的输入」</b>：成员看不到整个群的历史，
 * 只能看到我们拼给它的那一段。拼装策略直接决定它能不能接上上下文，
 * 所以这里刻意做了「最近 N 条 + 交付物清单」而不是全量灌入（见 {@link #buildAgentContext}）。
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

    /**
     * 分页读取群消息（游标分页，从最新往更早翻）。
     *
     * <p>群消息比单会话更容易堆积（几个人轮流发言、每批派活都落好几条），
     * 一次拉全量在长群里会明显卡顿。这里只取最近 N 条，往上游时再用 before 取更早的。
     *
     * <p>游标用 id 而不是 offset：调度过程中新消息不断追加，offset 会让翻页重叠或跳空。
     *
     * @param groupId 群 id
     * @param beforeId 只取 id 小于它的消息；null 表示从最新开始
     * @param limit 本页条数（1..200）
     */
    public PageVO<Map<String, Object>> pageByGroup(Long groupId, Long beforeId, int limit) {
        int want = Math.min(Math.max(limit, 1), 200);
        // 多取一条用于判断「还有没有更早的」
        int fetch = want + 1;
        List<TeamMessage> desc = messageMapper.selectList(new LambdaQueryWrapper<TeamMessage>()
                .eq(TeamMessage::getGroupId, groupId)
                .lt(beforeId != null, TeamMessage::getId, beforeId)
                .orderByDesc(TeamMessage::getId)
                .last("LIMIT " + fetch));
        boolean hasMore = desc.size() > want;
        List<TeamMessage> page = hasMore ? desc.subList(0, want) : desc;
        Long nextBefore = page.isEmpty() ? null : page.get(page.size() - 1).getId();
        List<Map<String, Object>> items = new ArrayList<>();
        for (TeamMessage m : page) {
            items.add(toView(m));
        }
        // 倒序取出、升序返回：前端按时间正序渲染
        java.util.Collections.reverse(items);
        return new PageVO<>(items, hasMore, nextBefore);
    }

    /** 落一条用户消息。 */
    public TeamMessage saveUser(Long groupId, String content) {
        return save(groupId, TeamMessage.ROLE_USER, null, "用户", content, null, null);
    }

    /** 落一条组长（核心 agent）消息。 */
    public TeamMessage saveManager(Long groupId, String content, Map<String, Object> meta) {
        return save(groupId, TeamMessage.ROLE_MANAGER, TeamRoles.MANAGER, "组长", content, null, meta);
    }

    /** 落一条成员（帮手）的成果消息。 */
    public TeamMessage saveAgent(
            Long groupId, String roleKey, String senderName, String content, Long taskId, Map<String, Object> meta) {
        return save(groupId, TeamMessage.ROLE_AGENT, roleKey, senderName, content, taskId, meta);
    }

    /** 落一条系统事件（建群、封存、错误等）。 */
    public TeamMessage saveSystem(Long groupId, String content) {
        return save(groupId, TeamMessage.ROLE_SYSTEM, null, "系统", content, null, null);
    }

    /**
     * 落一张计划卡（计划是独立消息类型，前端渲染成进度卡片而不是普通气泡）。
     *
     * <p>{@code content} 存一份人类可读的纯文本快照：即便前端渲染不出卡片
     * （老客户端、导出成 markdown 时），用户仍能看懂计划是什么。
     */
    public TeamMessage savePlan(Long groupId, String content, Map<String, Object> meta) {
        return save(groupId, TeamMessage.ROLE_PLAN, TeamRoles.MANAGER, "计划", content, null, meta);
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
     * 拼给某个成员的完整输入。
     *
     * <p>结构：群目标 → 当前计划 → 最近若干条群消息 → 已有交付物清单 → 本次任务。
     * <b>不灌全量历史</b>：长项目几万字全塞进去既贵，也会让成员分不清哪些是它该干的；
     * 「最近 N 条 + 产物清单」已足够它接上上下文，需要细看的东西它可以自己去读文件。
     *
     * @param group 群（取目标与计划）
     * @param member 本次干活的成员（取展示名与工作要点）
     * @param instruction 组长生成的任务指令
     * @param recentMessages 最近的群消息（已按时间正序）
     * @param artifacts 已有产物（供它参考/复用）
     */
    public String buildAgentContext(
            com.deepseek.harness.business.pojo.entity.TeamGroup group,
            TeamMember member,
            String instruction,
            List<TeamMessage> recentMessages,
            List<TeamArtifact> artifacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("【群】")
                .append(StringUtils.hasText(group.getTitle()) ? group.getTitle() : "未命名任务")
                .append('\n');
        if (StringUtils.hasText(group.getGoal())) {
            sb.append("【目标】").append(group.getGoal()).append('\n');
        }
        TeamPlan.Plan plan = TeamPlanCodec.parse(objectMapper, group.getPlanJson());
        if (!plan.milestones().isEmpty()) {
            sb.append("【当前计划】").append(plan.currentTitle()).append('\n');
        }
        sb.append("【你是谁】")
                .append(member.getDisplayName())
                .append(StringUtils.hasText(member.getDuty()) ? "（" + member.getDuty() + "）" : "")
                .append('\n');
        sb.append("【工作目录】就是本次会话的工作区，群里的同事都在这里干活。").append("你可以直接读他们产出的文件，自己产出的文件也放在这里。\n\n");

        appendMessages(sb, recentMessages);
        appendArtifacts(sb, artifacts);

        sb.append("\n========== 这次要你做的事 ==========\n");
        sb.append(instruction == null ? "" : instruction.trim()).append('\n');
        sb.append("\n做完直接说结论：做了什么、结果是什么、有什么问题。").append("产出文件时写在工作目录里，并说明文件名叫什么。不要写客套话。\n");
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

    /** 拼「已有交付物」段。 */
    private void appendArtifacts(StringBuilder sb, List<TeamArtifact> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return;
        }
        sb.append("\n========== 工作目录里已有的文件 ==========\n");
        int limit = Math.min(artifacts.size(), MAX_ARTIFACT_LIST);
        for (int i = 0; i < limit; i++) {
            TeamArtifact a = artifacts.get(i);
            sb.append("- ").append(a.getName());
            if (StringUtils.hasText(a.getRoleKey())) {
                sb.append("（").append(roleDisplayName(a.getRoleKey())).append(" 做的）");
            }
            sb.append('\n');
        }
        if (artifacts.size() > limit) {
            sb.append("- …另有 ").append(artifacts.size() - limit).append(" 份文件未列出\n");
        }
        sb.append("需要细节就直接读这些文件，别凭空猜。\n");
    }

    /** 消息正文超长时保留头尾，中间标注省略（避免一整份文档挤爆上下文）。 */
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

    /** 发言人的展示标签：用户 / 组长 / 某成员 / 系统 / 计划。 */
    private String speakerLabel(TeamMessage m) {
        String role = m.getRole() == null ? "" : m.getRole();
        return switch (role) {
            case TeamMessage.ROLE_USER -> "用户";
            case TeamMessage.ROLE_MANAGER -> "组长";
            case TeamMessage.ROLE_PLAN -> "计划";
            case TeamMessage.ROLE_AGENT -> StringUtils.hasText(m.getSenderName())
                    ? m.getSenderName()
                    : roleDisplayName(m.getSenderRoleKey());
            default -> "系统";
        };
    }

    /**
     * 成员展示名。
     *
     * <p>名字现在存在成员表里（角色由组长点名创建），因此这里拿不到库时只能用 roleKey 兜底。
     * 调用方应优先用 {@code team_member.display_name}，本方法只用于「产物/任务上只存了 roleKey」的场合。
     */
    public String roleDisplayName(String roleKey) {
        if (!StringUtils.hasText(roleKey)) {
            return "成员";
        }
        if (TeamRoles.MANAGER.equals(roleKey)) {
            return TeamRoles.MANAGER_ROLE.displayName();
        }
        return roleKey;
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
     * 把成员在群工作目录里产出的文件登记为交付物。
     *
     * <p><b>路径安全</b>：只有「按群目录解析后仍位于群目录内」的相对路径才会被接受，
     * 越界（如 {@code ../other/secret}）直接跳过。产物路径来自成员输出，属于不可信输入。
     *
     * @return 实际登记成功的产物条数
     */
    public int registerArtifacts(
            Long groupId, TeamMember member, Long taskId, Path groupDir, List<String> relativePaths) {
        if (relativePaths == null || relativePaths.isEmpty() || groupDir == null) {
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
            Path source = resolveInside(groupDir, rel);
            if (source == null) {
                log.warn("成员 {} 声明的产物路径越界，已跳过: {}", member.getRoleKey(), raw);
                continue;
            }
            if (!Files.isRegularFile(source)) {
                log.debug("成员 {} 声明的产物不存在或不是文件，已跳过: {}", member.getRoleKey(), rel);
                continue;
            }
            try {
                long size = Files.size(source);
                TeamArtifact artifact = new TeamArtifact();
                artifact.setGroupId(groupId);
                artifact.setTaskId(taskId);
                artifact.setRoleKey(member.getRoleKey());
                artifact.setName(fileNameOf(source));
                artifact.setPath(rel);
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
