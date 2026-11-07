package com.deepseek.harness.business.team;

import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.TeamArtifactMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.team.TeamRoles.Role;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 角色 agent 的执行器：把一次派活真正跑完。
 *
 * <p>四步：落任务 → 拼上下文并跑 agent（走 {@code ChatStreamService.runHeadless}）→ 收产物 → 落成果与状态。
 *
 * <p><b>为什么执行侧复用 ChatStreamService</b>：工具调用循环里已经有工具箱、权限门控、
 * 轮次上限、结果截断、上下文瘦身、落库重试、版本快照等一整套踩过坑的实现。
 * 团队协作的 agent 需要的正是这些能力，旁路复制一份必然逐渐走偏。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamAgentRunner {

    /**
     * 从 agent 结论里提取「产出的文件相对路径」。
     *
     * <p>为什么要用正则兜底：角色提示里已经要求它显式列出产物路径，但模型的输出格式并不稳定，
     * 常见写法有「产出的文件：xxx.md」「- xxx.md」「`xxx.md`」。三条规则依次尝试，
     * 都提取不到时再退回「扫描沙箱里的文本文件」（见 {@link #scanSandboxArtifacts}）——
     * 宁可多登记一份，也不要让用户看不到产出。
     */
    private static final Pattern ARTIFACT_LINE = Pattern.compile(
            "(?m)^[\\s\\-*(\\d.)]*(?:产出|产物|输出|文件|交付)[^\\n:：]{0,12}[:：]?\\s*`?([\\w./\\-]+\\.(?:md|txt|json|ya?ml|sql|java|py|js|ts|vue|xml|html|css|sh|properties|toml|gradle|kts|go|rs|rb|php|c|h|cpp|hpp))`?");

    private static final Pattern BACKTICK_FILE =
            Pattern.compile("`([\\w./\\-]+\\.(?:md|txt|json|ya?ml|sql|java|py|js|ts|vue|xml|html|css|sh))`");
    private static final Pattern BARE_FILE = Pattern.compile(
            "(?<![\\w/`])([\\w.\\-]+\\.(?:md|txt|json|ya?ml|sql|java|py|js|ts|vue|xml|html|css|sh))\\b");

    /** 沙箱兜底扫描时最多登记多少个文件（防止一个巨大的沙箱把产物表刷爆）。 */
    private static final int MAX_SCAN_FILES = 20;

    /** 兜底扫描时单文件大小上限：超过的当二进制/大文件跳过正文入库。 */
    private static final long SCAN_MAX_FILE_BYTES = 2_000_000;

    private static final String STATUS_IDLE = "idle";
    private static final String STATUS_WORKING = "working";
    private static final String STATUS_ERROR = "error";

    private final TeamTaskMapper taskMapper;
    private final TeamMemberMapper memberMapper;
    private final TeamArtifactMapper artifactMapper;
    private final TeamGroupService groupService;
    private final TeamMessageService messageService;
    private final TeamWorkspaceService workspaceService;
    private final ChatStreamService chatStreamService;
    private final HarnessProperties props;

    /** 一次派活的结果。 */
    public record Outcome(
            TeamTask task, String content, boolean ok, List<TeamArtifact> artifacts, List<String> progress) {

        /** 给调度器看的极简结论（避免把整篇文档塞进调度上下文）。 */
        public String briefForCoordinator(int maxChars) {
            if (!StringUtils.hasText(content)) {
                return ok ? "（已完成，但未返回文字结论）" : "（执行失败）";
            }
            String text = content.trim();
            if (text.length() <= maxChars) {
                return text;
            }
            return text.substring(0, maxChars) + "\n…（结论过长已截断）";
        }
    }

    /**
     * 派活并等待完成。
     *
     * <p>整个过程是同步的（带超时）：调度器串行推进各环节，这样「谁干完了、结论是什么」
     * 在下一步决策时一定是确定的，不需要在消息流里猜。
     *
     * @param group 群
     * @param role 本次执行的角色
     * @param member 角色成员（提供隐藏会话与沙箱）
     * @param stage 本次所属阶段
     * @param round 迭代轮次
     * @param instruction 派活指令
     * @param recentMessages 最近的群消息（拼给 agent 的上下文）
     * @param artifacts 共享区已有产物（让 agent 知道前面环节产出了什么）
     */
    public Outcome run(
            TeamGroup group,
            Role role,
            TeamMember member,
            String stage,
            int round,
            String instruction,
            List<TeamMessage> recentMessages,
            List<TeamArtifact> artifacts) {
        TeamTask task = createTask(group, role, member, stage, round, instruction);
        List<String> progress = new ArrayList<>();
        Long groupId = group.getId();
        try {
            markMember(groupId, member, STATUS_WORKING);
            Path sandbox = groupService.sandboxOf(member);
            Path shared = workspaceService.sharedDir(groupService.groupRoot(group));
            String prompt = messageService.buildAgentContext(group, role, instruction, recentMessages, artifacts);

            // 只把「值得让用户看见的过程」转成群内进度：思考与工具调用属于实现细节，
            // 全量推给群聊会让消息流变成日志墙，用户反而看不清进展。
            ChatStreamService.HeadlessResult result = chatStreamService.runHeadless(
                    member.getSessionId(),
                    prompt,
                    event -> collectProgress(event, role, progress),
                    Math.max(60, props.getTeamTaskTimeoutSeconds()) * 1000L);

            long elapsed = elapsedSince(task.getCreatedAt());
            if (!result.ok()) {
                String reason = result.cancelled()
                        ? (result.error() == null ? "执行被中断" : result.error())
                        : (result.error() == null ? "执行失败" : result.error());
                finishTask(task, TeamTask.STATUS_FAILED, null, reason, elapsed);
                markMember(groupId, member, STATUS_ERROR);
                return new Outcome(task, null, false, List.of(), progress);
            }

            String content = result.content() == null ? "" : result.content();
            // 只读角色（需求/设计/验收/反馈/项目经理）没有写文件工具，产出只存在于它的回复正文里。
            // 若只靠「提取它声明的路径」，这类角色永远交不出文件——用户拿不到需求清单与设计文档。
            // 因此这里由后端代写一份 markdown 落到它的沙箱，保持角色最小权限不变，同时保证有交付物。
            Path produced = materializeDocIfMissing(role, content, sandbox, task.getId());
            List<String> paths = produced != null
                    ? List.of(sandbox.relativize(produced).toString().replace('\\', '/'))
                    : extractArtifactPaths(content, sandbox, task.getId());
            int saved = messageService.collectArtifacts(groupId, member, task.getId(), sandbox, shared, paths);
            List<TeamArtifact> created = messageService.artifactsOfTask(groupId, task.getId());
            finishTask(task, TeamTask.STATUS_DONE, content, null, elapsed);
            markMember(groupId, member, STATUS_IDLE);
            log.info(
                    "项目群 {} 任务 {}（{}）完成：{}ms，产物 {} 份（声明 {} 条）",
                    groupId,
                    task.getId(),
                    role.roleKey(),
                    elapsed,
                    saved,
                    paths.size());
            return new Outcome(task, content, true, created, progress);
        } catch (Exception e) {
            long elapsed = elapsedSince(task.getCreatedAt());
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("项目群 {} 任务 {}（{}）执行异常: {}", groupId, task.getId(), role.roleKey(), reason, e);
            finishTask(task, TeamTask.STATUS_FAILED, null, reason, elapsed);
            markMember(groupId, member, STATUS_ERROR);
            return new Outcome(task, null, false, List.of(), progress);
        }
    }

    /** 把 agent 的无头事件收敛成「可读的进度行」。 */
    private void collectProgress(ChatStreamService.HeadlessEvent event, Role role, List<String> progress) {
        String name = event.name() == null ? "" : event.name();
        Object data = event.data();
        if ("tool".equals(name) && data instanceof Map<?, ?> map) {
            String title = stringOf(map.get("title"));
            String status = stringOf(map.get("status"));
            if (StringUtils.hasText(title) && "done".equals(status) && progress.size() < 30) {
                progress.add(title);
            }
        } else if ("notice".equals(name) && data instanceof Map<?, ?> map) {
            String message = stringOf(map.get("message"));
            if (StringUtils.hasText(message) && progress.size() < 30) {
                progress.add(message);
            }
        }
    }

    /**
     * 为只读角色把它的正文落成一份 markdown 文件（仅当沙箱里没产出任何文件时）。
     *
     * <p>为什么需要：需求收集师 / 需求分析师 / 设计文档输出师 / 验收师 / 反馈师默认只有只读权限，
     * 它们的产出天然只存在于回复正文里。若不代写，这些角色永远交不出交付物，
     * 用户在产物面板里只能看到代码落地师的文件——「需求清单、设计文档」这些最该沉淀的东西反而丢了。
     *
     * <p>为什么不直接给它们写权限：写权限还包含 run_command 等执行类工具，
     * 为了「能存个文档」而给一个只需要思考的角色配上执行能力，是拿安全换便利。
     * 由后端代写则两全：角色能力不变，交付物照样有。
     *
     * @return 代写的文件路径；已有产物或正文为空时返回 null
     *
     * <p>包内可见（而非 private）以便同包单测直接驱动该行为（见 TeamAgentRunnerDocFallbackTest）。
     */
    Path materializeDocIfMissing(Role role, String content, Path sandbox, Long taskId) {
        if (sandbox == null || !StringUtils.hasText(content)) {
            return null;
        }
        Path target = sandbox.resolve(defaultDocName(role.roleKey()));
        // 只排除「本轮任务产出的**其它**文件」：
        //   - 本轮它自己写了别的文件（比如设计文档输出师顺手补了个 schema.sql），就不要再硬塞一份文档；
        //   - 但不能因为「上一轮留下的同名文档还在」就跳过——那会让这一版的结论永远落不了盘
        //     （用户的产物面板里会一直躺着旧内容，看起来像「改了却没生效」）。
        List<String> produced = scanSandboxArtifacts(sandbox, taskId).stream()
                .filter(path ->
                        !path.equals(sandbox.relativize(target).toString().replace('\\', '/')))
                .toList();
        if (!produced.isEmpty()) {
            return null;
        }
        try {
            Files.createDirectories(sandbox);
            // 同名覆盖：同一角色多轮迭代时产物面板里永远是最新版，而不是堆一堆 v1/v2/v3
            Files.writeString(target, content, java.nio.charset.StandardCharsets.UTF_8);
            log.info("角色 {} 未产出文件，已由后端代写交付文档 {}", role.roleKey(), target.getFileName());
            return target;
        } catch (Exception e) {
            log.warn("代写角色 {} 的交付文档失败: {}", role.roleKey(), e.getMessage());
            return null;
        }
    }

    /** 各角色默认交付文档名（固定的好处是同一环节反复迭代时覆盖同一份，而不是堆一堆 v1/v2）。 */
    private String defaultDocName(String roleKey) {
        return switch (roleKey) {
            case TeamRoles.REQUIREMENT_COLLECTOR -> "requirements.md";
            case TeamRoles.REQUIREMENT_ANALYST -> "requirement-spec.md";
            case TeamRoles.DESIGN_WRITER -> "design.md";
            case TeamRoles.ACCEPTOR -> "acceptance-report.md";
            case TeamRoles.FEEDBACK_HANDLER -> "feedback.md";
            default -> roleKey + "-report.md";
        };
    }

    /** 建任务记录（状态 pending → running）。 */
    private TeamTask createTask(
            TeamGroup group, Role role, TeamMember member, String stage, int round, String instruction) {
        TeamTask task = new TeamTask();
        task.setGroupId(group.getId());
        task.setRound(Math.max(1, round));
        task.setRoleKey(role.roleKey());
        task.setStage(stage);
        task.setInstruction(instruction == null ? "" : instruction);
        task.setStatus(TeamTask.STATUS_RUNNING);
        task.setSessionId(member.getSessionId());
        task.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(task);
        return task;
    }

    /** 结束任务并回填结论/失败原因/耗时。 */
    private void finishTask(TeamTask task, String status, String summary, String error, long elapsedMs) {
        task.setStatus(status);
        task.setSummary(summary);
        task.setError(error != null && error.length() > 1000 ? error.substring(0, 1000) : error);
        task.setDurationMs((int) Math.min(elapsedMs, Integer.MAX_VALUE));
        task.setFinishedAt(LocalDateTime.now());
        try {
            taskMapper.updateById(task);
        } catch (Exception e) {
            // 状态回填失败只影响面板展示，不影响已经产出的成果，不该抛出去让整轮调度崩掉
            log.warn("回填任务 {} 状态失败: {}", task.getId(), e.getMessage());
        }
    }

    /** 更新成员运行状态（失败只记日志：这是展示态，不影响执行结果）。 */
    private void markMember(Long groupId, TeamMember member, String status) {
        try {
            member.setStatus(status);
            memberMapper.updateById(member);
        } catch (Exception e) {
            log.warn("更新项目群 {} 成员 {} 状态失败: {}", groupId, member.getRoleKey(), e.getMessage());
        }
    }

    /** 任务耗时（毫秒）。 */
    private long elapsedSince(LocalDateTime start) {
        if (start == null) {
            return 0;
        }
        return Math.max(
                0, java.time.Duration.between(start, LocalDateTime.now()).toMillis());
    }

    /**
     * 从结论文本里提取产物相对路径。
     *
     * <p>三级兜底：显式「产出：xxx」行 → 任意反引号包裹的文件名 → 裸文件名；
     * 全都提取不到时，扫描沙箱里「本次任务期间被修改过的文本文件」（见 {@link #scanSandboxArtifacts}）。
     * 兜底的意义：模型经常把文件写了却忘了在结论里说，用户不该因此看不到产出。
     */
    List<String> extractArtifactPaths(String content, Path sandbox, Long taskId) {
        List<String> found = new ArrayList<>();
        if (StringUtils.hasText(content)) {
            collectMatches(ARTIFACT_LINE, content, found);
            if (found.isEmpty()) {
                collectMatches(BACKTICK_FILE, content, found);
            }
            if (found.isEmpty()) {
                collectMatches(BARE_FILE, content, found);
            }
        }
        if (found.isEmpty()) {
            found.addAll(scanSandboxArtifacts(sandbox, taskId));
        }
        return found;
    }

    private void collectMatches(Pattern pattern, String content, List<String> out) {
        Matcher matcher = pattern.matcher(content);
        while (matcher.find() && out.size() < MAX_SCAN_FILES) {
            String path = matcher.group(1).trim();
            if (StringUtils.hasText(path) && !out.contains(path)) {
                out.add(path);
            }
        }
    }

    /**
     * 兜底：扫描沙箱里「本次任务开始后修改过」的文本文件。
     *
     * <p>只挑任务创建之后被改动的文件：否则第一次派活就会把整个沙箱（可能包含上一轮的产出）
     * 全部登记一遍，产物列表很快变成垃圾场。深度限制在 3 层，跳过依赖/构建目录。
     */
    private List<String> scanSandboxArtifacts(Path sandbox, Long taskId) {
        List<String> out = new ArrayList<>();
        if (sandbox == null || !Files.isDirectory(sandbox)) {
            return out;
        }
        TeamTask task = taskId == null ? null : taskMapper.selectById(taskId);
        LocalDateTime since = task == null || task.getCreatedAt() == null
                ? LocalDateTime.now().minusMinutes(30)
                : task.getCreatedAt().minusSeconds(5);
        try (Stream<Path> walk = Files.walk(sandbox, 3)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !isNoise(p, sandbox))
                    .filter(p -> modifiedAfter(p, since))
                    .limit(MAX_SCAN_FILES)
                    .forEach(p -> {
                        try {
                            if (Files.size(p) <= SCAN_MAX_FILE_BYTES) {
                                out.add(sandbox.relativize(p).toString().replace('\\', '/'));
                            }
                        } catch (Exception ignored) {
                            // 单个文件读不到就跳过
                        }
                    });
        } catch (Exception e) {
            log.warn("扫描沙箱产物失败 {}: {}", sandbox, e.getMessage());
        }
        return out;
    }

    /** 是否属于噪音目录/隐藏文件（不当作交付物登记）。 */
    private boolean isNoise(Path file, Path sandbox) {
        Path rel = sandbox.relativize(file);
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

    /** 文件是否在指定时间之后被修改过。 */
    private boolean modifiedAfter(Path file, LocalDateTime since) {
        try {
            LocalDateTime modified = LocalDateTime.ofInstant(
                    Files.getLastModifiedTime(file).toInstant(), java.time.ZoneId.systemDefault());
            return modified.isAfter(since);
        } catch (Exception e) {
            return false;
        }
    }

    private String stringOf(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 任务视图（供接口返回）。 */
    public Map<String, Object> taskView(TeamTask task) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", task.getId());
        item.put("round", task.getRound());
        item.put("roleKey", task.getRoleKey());
        item.put("roleName", messageService.roleDisplayName(task.getRoleKey()));
        item.put("stage", task.getStage());
        item.put("stageLabel", TeamMessageService.stageLabel(task.getStage()));
        item.put("instruction", task.getInstruction());
        item.put("summary", task.getSummary());
        item.put("status", task.getStatus());
        item.put("error", task.getError());
        item.put("durationMs", task.getDurationMs());
        item.put("createdAt", task.getCreatedAt());
        item.put("finishedAt", task.getFinishedAt());
        return item;
    }
}
