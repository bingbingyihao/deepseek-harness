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
 * 成员 agent 的执行器：把一次派活真正跑完。
 *
 * <p>四步：落任务 → 拼上下文并跑 agent（走 {@code ChatStreamService.runHeadless}）→ 登记产物 → 落结论与状态。
 *
 * <p><b>为什么执行侧复用 ChatStreamService</b>：工具调用循环里已经有工具箱、权限门控、
 * 轮次上限、结果截断、上下文瘦身、落库重试、版本快照等一整套踩过坑的实现。
 * 团队协作的 agent 需要的正是这些能力，旁路复制一份必然逐渐走偏。
 *
 * <p><b>与早期版本的关键区别</b>：不再有「沙箱 → shared/ 的中转复制」，
 * 也不再需要「给只读角色代写文档」那套特例——所有成员都在群工作目录里干活，
 * 它写了什么文件，下一个成员与用户都能直接看到。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamAgentRunner {

    /**
     * 文件名允许出现的字符（含 / 以便匹配 docs/api.md 这类带目录的相对路径）。
     *
     * <p><b>必须包含中文（以及任何 Unicode 字母/数字）</b>：早期用 {@code \w} 只认 ASCII，
     * 于是「行程.csv」「预算表.xlsx」这类名字一个都提取不到——而这恰恰是做行程、做报表时
     * 最常见的交付物名字。产物登记不上，用户就会觉得「它说做完了，但我什么都没拿到」。
     */
    private static final String FILE_PATH_CHARS = "[\\p{L}\\p{N}._\\-/]";

    /**
     * 认作「交付物」的扩展名。
     *
     * <p>覆盖的不只是代码文件：文档、表格、演示、图片、压缩包都算，
     * 因为这套功能要能写论文、做行程表、交付设计稿，而不只是写代码。
     *
     * <p><b>长扩展名必须排在短的前面</b>（csv 在 c 之前、xlsx 在 xls 之前）：
     * 正则交替是「先匹配先生效」，若 {@code c} 排在 {@code csv} 之前，
     * 「行程.csv」会被截成「行程.c」——登记的产物名就成了错的。
     */
    private static final String DOC_EXTENSIONS = String.join(
            "|",
            "markdown",
            "properties",
            "gradle",
            "csv",
            "tsv",
            "xlsx?",
            "docx?",
            "pptx?",
            "json",
            "ya?ml",
            "toml",
            "kts",
            "md",
            "txt",
            "sql",
            "java",
            "py",
            "js",
            "ts",
            "tsx",
            "jsx",
            "vue",
            "xml",
            "html",
            "css",
            "scss",
            "sh",
            "bat",
            "ps1",
            "go",
            "rs",
            "rb",
            "php",
            "cpp",
            "hpp",
            "cs",
            "swift",
            "kt",
            "pdf",
            "png",
            "jpe?g",
            "svg",
            "gif",
            "webp",
            "zip",
            "gz",
            "tar",
            "c",
            "h");

    /**
     * 从 agent 结论里提取「产出的文件相对路径」。
     *
     * <p>为什么要用正则兜底：提示里已经要求它显式列出产物路径，但模型的输出格式并不稳定，
     * 常见写法有「产出的文件：xxx.md」「- xxx.md」「`xxx.md`」。三条规则依次尝试，
     * 都提取不到时再退回「扫描工作目录里本次任务期间变动过的文件」（见 {@link #scanNewArtifacts}）——
     * 宁可多登记一份，也不要让用户看不到产出。
     */
    private static final Pattern ARTIFACT_LINE =
            Pattern.compile("(?m)^[\\s\\-*(\\d.)]*(?:产出|产物|输出|文件|交付|写了|保存)[^\\n:：]{0,12}[:：]?\\s*`?(" + FILE_PATH_CHARS
                    + "+\\.(?:" + DOC_EXTENSIONS + "))`?");

    private static final Pattern BACKTICK_FILE =
            Pattern.compile("`(" + FILE_PATH_CHARS + "+\\.(?:" + DOC_EXTENSIONS + "))`");

    private static final Pattern BARE_FILE = Pattern.compile(
            "(?<![" + FILE_PATH_CHARS + "`])(" + FILE_PATH_CHARS + "+\\.(?:" + DOC_EXTENSIONS + "))(?![\\p{L}\\p{N}])");

    /** 兜底扫描时最多登记多少个文件（防止一个巨大的目录把产物表刷爆）。 */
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
    private final ChatStreamService chatStreamService;
    private final HarnessProperties props;

    /** 一次派活的结果。 */
    public record Outcome(
            TeamTask task, String content, boolean ok, List<TeamArtifact> artifacts, List<String> progress) {

        /** 给组长看的极简结论（避免把整篇文档塞进决策上下文）。 */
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
     * <p>整个过程是同步的（带超时）：这个方法本身被调度器放进线程池并行调用，
     * 所以「同步」指的是「调用线程会阻塞到这次派活结束」，而不是「全群串行」。
     *
     * @param group 群
     * @param member 本次执行任务的成员
     * @param task 已创建的任务（由调度器统一建，便于同一批任务共享 batchNo）
     * @param instruction 派活指令
     * @param recentMessages 最近的群消息（拼给 agent 的上下文）
     * @param artifacts 工作目录里已有产物（让 agent 知道前面的人做了什么）
     */
    public Outcome run(
            TeamGroup group,
            TeamMember member,
            TeamTask task,
            String instruction,
            List<TeamMessage> recentMessages,
            List<TeamArtifact> artifacts) {
        List<String> progress = new ArrayList<>();
        Long groupId = group.getId();
        try {
            markMember(groupId, member, STATUS_WORKING);
            Path groupDir = groupService.groupDir(group);
            String prompt = messageService.buildAgentContext(group, member, instruction, recentMessages, artifacts);

            // 只把「值得让用户看见的过程」转成群内进度：思考与工具调用属于实现细节，
            // 全量推给群聊会让消息流变成日志墙，用户反而看不清进展。
            // member.getModel() 是群成员面板里按成员选的模型（便宜活交给小模型）。
            // 必须显式传进去：这个字段此前只被写入与展示，执行时从未读取，
            // 表现为「给某成员指定了模型，跑起来还是全群同一个」。
            // 为 null 时退回会话归属人的活跃提供商模型。
            ChatStreamService.HeadlessResult result = chatStreamService.runHeadless(
                    member.getSessionId(),
                    prompt,
                    event -> collectProgress(event, progress),
                    Math.max(60, props.getTeamTaskTimeoutSeconds()) * 1000L,
                    member.getModel());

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
            List<String> paths = extractArtifactPaths(content, groupDir, task.getId());
            int saved = messageService.registerArtifacts(groupId, member, task.getId(), groupDir, paths);
            List<TeamArtifact> created = messageService.artifactsOfTask(groupId, task.getId());
            finishTask(task, TeamTask.STATUS_DONE, content, null, elapsed);
            markMember(groupId, member, STATUS_IDLE);
            log.info(
                    "群 {} 任务 {}（{}）完成：{}ms，产物 {} 份（声明 {} 条）",
                    groupId,
                    task.getId(),
                    member.getRoleKey(),
                    elapsed,
                    saved,
                    paths.size());
            return new Outcome(task, content, true, created, progress);
        } catch (Exception e) {
            long elapsed = elapsedSince(task.getCreatedAt());
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("群 {} 任务 {}（{}）执行异常: {}", groupId, task.getId(), member.getRoleKey(), reason, e);
            finishTask(task, TeamTask.STATUS_FAILED, null, reason, elapsed);
            markMember(groupId, member, STATUS_ERROR);
            return new Outcome(task, null, false, List.of(), progress);
        }
    }

    /** 把 agent 的无头事件收敛成「可读的进度行」。 */
    private void collectProgress(ChatStreamService.HeadlessEvent event, List<String> progress) {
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

    /** 建任务记录（状态 pending → running）。包内可见以便调度器同批建任务。 */
    TeamTask createTask(
            Long groupId,
            int round,
            int batchNo,
            String roleKey,
            String milestone,
            String instruction,
            Long sessionId) {
        TeamTask task = new TeamTask();
        task.setGroupId(groupId);
        task.setRound(Math.max(1, round));
        task.setBatchNo(batchNo);
        task.setRoleKey(roleKey);
        task.setMilestone(milestone);
        task.setInstruction(instruction == null ? "" : instruction);
        task.setStatus(TeamTask.STATUS_RUNNING);
        task.setSessionId(sessionId);
        task.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(task);
        return task;
    }

    /** 结束任务并回填结论/失败原因/耗时。 */
    void finishTask(TeamTask task, String status, String summary, String error, long elapsedMs) {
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
            log.warn("更新群 {} 成员 {} 状态失败: {}", groupId, member.getRoleKey(), e.getMessage());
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
     * <p>三级规则<b>取并集</b>而不是「前一级有结果就停」：显式「产出：xxx」行最可靠，
     * 但一句「产物：行程.csv、预算.xlsx」里并列的第二个文件名未必符合「产出+冒号」的形态，
     * 只认第一级就会漏登记其中一半。三级都跑一遍后按出现顺序去重，能捞全同一段话里提到的所有文件。
     *
     * <p>全都没有命中时，扫描工作目录里「本次任务期间被修改过的文件」（见 {@link #scanNewArtifacts}）：
     * 模型经常把文件写了却忘了在结论里说，用户不该因此看不到产出。
     */
    List<String> extractArtifactPaths(String content, Path groupDir, Long taskId) {
        List<String> found = new ArrayList<>();
        if (StringUtils.hasText(content)) {
            collectMatches(ARTIFACT_LINE, content, found);
            collectMatches(BACKTICK_FILE, content, found);
            collectMatches(BARE_FILE, content, found);
        }
        if (found.isEmpty()) {
            found.addAll(scanNewArtifacts(groupDir, taskId));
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
     * 兜底：扫描工作目录里「本次任务开始后修改过」的文件。
     *
     * <p>只挑任务创建之后被改动的文件：否则第一次派活就会把整个目录（可能包含上一轮的产出、
     * 甚至用户自己放进来的项目代码）全部登记一遍，产物列表很快变成垃圾场。
     * 深度限制在 3 层，跳过依赖/构建目录。
     */
    private List<String> scanNewArtifacts(Path groupDir, Long taskId) {
        List<String> out = new ArrayList<>();
        if (groupDir == null || !Files.isDirectory(groupDir)) {
            return out;
        }
        TeamTask task = taskId == null ? null : taskMapper.selectById(taskId);
        LocalDateTime since = task == null || task.getCreatedAt() == null
                ? LocalDateTime.now().minusMinutes(30)
                : task.getCreatedAt().minusSeconds(5);
        try (Stream<Path> walk = Files.walk(groupDir, 3)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !isNoise(p, groupDir))
                    .filter(p -> modifiedAfter(p, since))
                    .limit(MAX_SCAN_FILES)
                    .forEach(p -> {
                        try {
                            if (Files.size(p) <= SCAN_MAX_FILE_BYTES) {
                                out.add(groupDir.relativize(p).toString().replace('\\', '/'));
                            }
                        } catch (Exception ignored) {
                            // 单个文件读不到就跳过
                        }
                    });
        } catch (Exception e) {
            log.warn("扫描工作目录产物失败 {}: {}", groupDir, e.getMessage());
        }
        return out;
    }

    /** 是否属于噪音目录/隐藏文件（不当作交付物登记）。 */
    private boolean isNoise(Path file, Path groupDir) {
        Path rel = groupDir.relativize(file);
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
        item.put("batchNo", task.getBatchNo());
        item.put("roleKey", task.getRoleKey());
        item.put("roleName", memberNameOf(task.getGroupId(), task.getRoleKey()));
        item.put("milestone", task.getMilestone());
        item.put("instruction", task.getInstruction());
        item.put("summary", task.getSummary());
        item.put("status", task.getStatus());
        item.put("error", task.getError());
        item.put("durationMs", task.getDurationMs());
        item.put("createdAt", task.getCreatedAt());
        item.put("finishedAt", task.getFinishedAt());
        return item;
    }

    /**
     * 取成员展示名（查库失败时退回 roleKey）。
     *
     * <p>名字现在存在 {@code team_member} 里（角色是数据不是代码），因此这里必须查库；
     * 但面板展示名拿不到时不该让整个任务列表接口失败，所以查不到就退回 key。
     */
    private String memberNameOf(Long groupId, String roleKey) {
        if (groupId == null || !StringUtils.hasText(roleKey)) {
            return "";
        }
        if (TeamRoles.MANAGER.equals(roleKey)) {
            return TeamRoles.MANAGER_ROLE.displayName();
        }
        try {
            return groupService.requireMember(groupId, roleKey).getDisplayName();
        } catch (Exception e) {
            return roleKey;
        }
    }

    /** 产物登记器（供调度器/导出复用）。 */
    public TeamArtifactMapper artifactMapper() {
        return artifactMapper;
    }
}
