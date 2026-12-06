package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.TeamArtifact;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.DeepSeekClient;
import com.deepseek.harness.business.service.ProviderService;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 核心调度器：群的负责人（组长）的大脑。
 *
 * <p>一条用户消息进来后的流程：
 * <ol>
 *   <li>落用户消息；</li>
 *   <li><b>没有计划就先规划一次</b>：组长把目标拆成几个里程碑，并点名需要哪些帮手；</li>
 *   <li>循环「决策 → 并行派活 → 复盘」：每批可以同时派多个互不依赖的任务，
 *       全部回来后组长评估结果、更新计划、汇报进展，再决定下一步；</li>
 *   <li>直到组长判断「该问用户」或「本轮结束」，或达到单轮批次上限。</li>
 * </ol>
 *
 * <p><b>为什么是「分批并行」而不是「一次性全并行」</b>：真实工作的下一步往往依赖上一步的结果
 * （路线定不下来就不知道该订哪的酒店）。每批结束后重新决策，能让调度看到最新产出；
 * 而批次内部互不依赖的部分同时跑，才不会像流水线那样一步一停。
 *
 * <p><b>为什么每次重新决策，而不是一次性规划全流程</b>：同上——一次性规划必然在第一次偏离计划后
 * 就失去意义。计划是"当前认为该怎么做"，不是"必须照做的合同"，所以它每批都会被组长修正。
 *
 * <p><b>防跑飞的四道闸</b>：单轮批次上限、单任务超时（在 runner 内）、
 * 成员数量上限、同一成员连续失败超过阈值后不再自动重试（改为把问题摊给用户）。
 *
 * <p><b>用户可以随时插话</b>：一批任务跑十几分钟是常态，此时不该把用户锁在门外。
 * 进行中发来的消息不当错误，而是「插话」——落库并推给前端，同时注入正在干活的成员会话，
 * 并排进队列由下一次决策消费（见 {@link #submit}）。
 */
@Slf4j
@Service
public class TeamCoordinator {

    /** 决策动作：派活（一批可能多个）。 */
    private static final String ACTION_ASSIGN = "assign";

    /** 决策动作：需要用户拍板，本轮到此为止。 */
    private static final String ACTION_ASK_USER = "ask_user";

    /** 决策动作：本轮结束。 */
    private static final String ACTION_FINISH = "finish";

    /** 一轮调度最多决策次数（防止「追问 → 回答 → 再追问」自己绕圈）。 */
    private static final int MAX_DECISIONS_PER_TURN = 24;

    /** 成员结论进决策上下文时的截断长度（不把整篇文档塞进决策请求）。 */
    private static final int RESULT_CONTEXT_CHARS = 2000;

    /** 同一成员连续失败达到该次数后，不再自动重试，改为把问题摊给用户。 */
    private static final int MAX_SAME_MEMBER_FAILURES = 2;

    /** 单批任务的等待上限系数：任务自身有超时，这里只是防止调度线程被某个卡死的任务永久挂住。 */
    private static final long BATCH_TIMEOUT_GRACE_SECONDS = 120;

    /** 受理结果：开启新一轮调度。 */
    public static final String MODE_STARTED = "started";

    /** 受理结果：插进了正在跑的那一轮（不新开一轮）。 */
    public static final String MODE_SUPPLEMENT = "supplement";

    private final TeamGroupService groupService;
    private final TeamMessageService messageService;
    private final TeamAgentRunner agentRunner;
    private final TeamTaskMapper taskMapper;
    private final ProviderService providerService;
    private final DeepSeekClient deepSeekClient;
    private final ChatStreamService chatStreamService;
    private final TeamEventHub eventHub;
    private final HarnessProperties props;
    private final ObjectMapper objectMapper;

    /** 单轮调度期间允许排队等待消费的插话条数上限。 */
    private static final int MAX_PENDING_INPUTS = 20;

    /** 群 → 是否在跑调度（同一群同时只允许一次调度，避免两条指令交叉派活）。 */
    private final Map<Long, Boolean> runningGroups = new ConcurrentHashMap<>();

    /**
     * 群 → 用户在调度进行中追加的插话（待调度器下一次决策时消费）。
     *
     * <p>插话同时走两条路：① 注入正在干活的成员会话，它若正处在两轮模型调用之间，
     * 下一次调用就能看到；② 进本队列，由调度器在下一次决策时并进「用户刚说的话」。
     * 两条路都不修改正在进行的这次模型调用，避免破坏 tool_calls 与 tool 结果的配对关系。
     */
    private final Map<Long, ConcurrentLinkedQueue<String>> pendingInputs = new ConcurrentHashMap<>();

    /**
     * 群 → 当前正在干活的成员会话 id 集合（一批可能有多个）。
     *
     * <p>只用于把插话注入到「真正在跑的那些 agent」，不作为权限或状态来源。
     */
    private final Map<Long, java.util.Set<Long>> workingSessions = new ConcurrentHashMap<>();

    /** 调度执行线程池：一批任务在这里并行跑，线程数即单批并行上限。 */
    private final ExecutorService executor;

    public TeamCoordinator(
            TeamGroupService groupService,
            TeamMessageService messageService,
            TeamAgentRunner agentRunner,
            TeamTaskMapper taskMapper,
            ProviderService providerService,
            DeepSeekClient deepSeekClient,
            ChatStreamService chatStreamService,
            TeamEventHub eventHub,
            HarnessProperties props,
            ObjectMapper objectMapper) {
        this.groupService = groupService;
        this.messageService = messageService;
        this.agentRunner = agentRunner;
        this.taskMapper = taskMapper;
        this.providerService = providerService;
        this.deepSeekClient = deepSeekClient;
        this.chatStreamService = chatStreamService;
        this.eventHub = eventHub;
        this.props = props;
        this.objectMapper = objectMapper;
        this.executor = Executors.newFixedThreadPool(parallelLimit(), threadFactory());
    }

    /**
     * 单批并行上限（配置值再夹一层硬上限）。
     *
     * <p>props 可能为 null（单测直接 new 时不注入配置），此时按默认 10 处理。
     */
    int parallelLimit() {
        int configured = props == null ? TeamRoles.MAX_PARALLEL : props.getTeamMaxParallel();
        if (configured <= 0) {
            configured = TeamRoles.MAX_PARALLEL;
        }
        return Math.min(configured, TeamRoles.MAX_PARALLEL);
    }

    private static ThreadFactory threadFactory() {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, "team-coordinator-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    /** 应用关闭时收敛线程池，避免残留线程。 */
    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /** 事件发布口（由 SSE 广播实现注入）。 */
    @FunctionalInterface
    public interface EventSink {
        void publish(String name, Object data);
    }

    /**
     * 组长的一次调度决策。
     *
     * @param action assign / ask_user / finish
     * @param assignments 本批要派的任务（assign 时至少一个）
     * @param roles 需要新点名的帮手（组长发现缺人时才给）
     * @param milestones 组长修正后的里程碑（为空表示计划不变）
     * @param speak 要发给用户看的话
     * @param planGoal 组长修正后的目标
     */
    public record Decision(
            String action,
            List<TeamPlan.Assignment> assignments,
            List<TeamPlan.RoleSpec> roles,
            List<TeamPlan.Milestone> milestones,
            String planGoal,
            String speak) {}

    /** 该群当前是否有调度在跑。 */
    public boolean isRunning(Long groupId) {
        return runningGroups.containsKey(groupId);
    }

    /**
     * 处理一条用户消息。
     *
     * <p>两种情形：
     * <ul>
     *   <li>群里空闲：开启新一轮调度（异步执行，立即返回，过程走事件流）；</li>
     *   <li>群里已有调度在跑：<b>不当成错误</b>，而是当「插话」处理。</li>
     * </ul>
     *
     * @return {@link #MODE_STARTED}（开启新一轮）或 {@link #MODE_SUPPLEMENT}（插进了进行中的那一轮）
     */
    public String submit(Long groupId, String content, EventSink events) {
        TeamGroup group = groupService.require(groupId);
        if (TeamGroupService.STATUS_ARCHIVED.equals(group.getStatus())) {
            throw new BizException(400, "这个群已封存，请先解封再继续");
        }
        boolean acquired = runningGroups.putIfAbsent(groupId, Boolean.TRUE) == null;
        TeamMessage userMessage;
        try {
            // 用户消息先落库：即便调度随即失败，用户也能看到自己说了什么（而不是消息凭空消失）
            userMessage = messageService.saveUser(groupId, content);
            groupService.renameIfUnnamed(groupId, content);
            groupService.touch(groupId);
            if (!acquired) {
                // 已有调度在跑：这条消息作为「插话」排进队列，交给正在跑的那一轮消费。
                enqueueInput(groupId, content);
            }
        } catch (RuntimeException e) {
            if (acquired) {
                runningGroups.remove(groupId);
            }
            throw e;
        }
        events.publish("message", messageService.toView(userMessage));
        if (!acquired) {
            injectToWorkingAgents(groupId, content);
            log.info("群 {} 已有调度在跑，用户消息按插话处理", groupId);
            return MODE_SUPPLEMENT;
        }
        try {
            executor.execute(() -> runTurn(groupId, content, events));
        } catch (RuntimeException e) {
            runningGroups.remove(groupId);
            log.error("群 {} 的调度任务提交失败: {}", groupId, e.getMessage(), e);
            throw new BizException(503, "服务正在关闭或繁忙，请稍后重试");
        }
        return MODE_STARTED;
    }

    /** 插话入队（超过上限时丢弃最早的一条）。包内可见以便单测直接驱动。 */
    void enqueueInput(Long groupId, String content) {
        if (!StringUtils.hasText(content)) {
            return;
        }
        ConcurrentLinkedQueue<String> queue =
                pendingInputs.computeIfAbsent(groupId, k -> new ConcurrentLinkedQueue<>());
        queue.add(content.trim());
        while (queue.size() > MAX_PENDING_INPUTS) {
            queue.poll();
        }
    }

    /** 取走并清空当前排队的插话（调度器在每次决策前调用）。 */
    String drainPendingInputs(Long groupId) {
        ConcurrentLinkedQueue<String> queue = pendingInputs.get(groupId);
        if (queue == null || queue.isEmpty()) {
            return null;
        }
        List<String> drained = new ArrayList<>();
        String item;
        while ((item = queue.poll()) != null) {
            drained.add(item);
        }
        if (drained.isEmpty()) {
            return null;
        }
        return drained.size() == 1 ? drained.get(0) : String.join("\n", drained);
    }

    /** 清空该群的插话队列。 */
    void clearPendingInputs(Long groupId) {
        ConcurrentLinkedQueue<String> queue = pendingInputs.get(groupId);
        if (queue != null) {
            queue.clear();
        }
    }

    /** 队列里是否还有待消费的插话。 */
    boolean hasPendingInputs(Long groupId) {
        ConcurrentLinkedQueue<String> queue = pendingInputs.get(groupId);
        return queue != null && !queue.isEmpty();
    }

    /**
     * 把插话注入正在干活的所有成员会话（走 {@code ChatStreamService#supplement}）。
     *
     * <p>best-effort：注入失败不影响主流程，因为这条插话已经排进调度队列。
     * 一批可能有多个成员在跑，因此这里是"都试一遍"而不是"只发一个"。
     */
    private void injectToWorkingAgents(Long groupId, String content) {
        java.util.Set<Long> sessionIds = workingSessions.get(groupId);
        if (sessionIds == null || sessionIds.isEmpty() || !StringUtils.hasText(content)) {
            return;
        }
        List<Long> snapshot;
        synchronized (sessionIds) {
            snapshot = new ArrayList<>(sessionIds);
        }
        for (Long sessionId : snapshot) {
            try {
                int applied = chatStreamService.supplement(sessionId, content);
                if (applied > 0) {
                    log.info("群 {} 的插话已注入成员会话 {}", groupId, sessionId);
                }
            } catch (Exception e) {
                // 超出单轮插话上限、或该成员刚刚结束：都属正常情形，交给调度队列兜住
                log.debug("群 {} 的插话注入成员会话 {} 未成功（{}）", groupId, sessionId, e.getMessage());
            }
        }
    }

    /**
     * 停止该群正在进行的调度。
     *
     * <p>做三件事：摘下运行标记、取消正在干活的所有成员 agent、把仍显示「执行中」的任务标记为已取消。
     * 已落库的消息与产物一律不动——停的是「继续干活」，不是「撤回已经做出来的东西」。
     */
    public boolean stop(Long groupId) {
        boolean wasRunning = runningGroups.remove(groupId) != null;
        for (TeamMember member : groupService.members(groupId)) {
            if (member.getSessionId() != null && !member.isManager()) {
                try {
                    chatStreamService.cancel(member.getSessionId());
                } catch (Exception e) {
                    log.warn("停止群 {} 的成员 {} 失败: {}", groupId, member.getRoleKey(), e.getMessage());
                }
            }
        }
        clearPendingInputs(groupId);
        workingSessions.remove(groupId);
        cancelRunningTasks(groupId);
        // 被中断的那一步不会再走到收尾分支，这里主动把 working 复位：
        // 否则侧栏的小绿点会一直亮着，直到下一次刷新列表才熄灭
        resetWorkingMembers(groupId);
        return wasRunning;
    }

    /**
     * 本轮迭代轮次：用户每发一条消息算一轮，用于区分「第几次迭代」。
     *
     * <p>用「用户消息条数」而不是单独维护一个自增字段：它天然与真实交互次数一致，
     * 也不会因为历史数据迁移或并发写而漂移。
     */
    private int currentRound(Long groupId) {
        try {
            Long count = messageService.countUserMessages(groupId);
            return (int) Math.max(1, count == null ? 1 : count);
        } catch (Exception e) {
            log.warn("统计群 {} 的迭代轮次失败，按第 1 轮处理: {}", groupId, e.getMessage());
            return 1;
        }
    }

    /** 把该群所有「执行中」的任务标记为已取消。 */
    private void cancelRunningTasks(Long groupId) {
        try {
            List<TeamTask> running = taskMapper.selectList(new LambdaQueryWrapper<TeamTask>()
                    .eq(TeamTask::getGroupId, groupId)
                    .eq(TeamTask::getStatus, TeamTask.STATUS_RUNNING));
            for (TeamTask task : running) {
                task.setStatus(TeamTask.STATUS_CANCELLED);
                task.setError("被用户停止");
                task.setFinishedAt(LocalDateTime.now());
                taskMapper.updateById(task);
            }
        } catch (Exception e) {
            log.warn("回填群 {} 的取消状态失败: {}", groupId, e.getMessage());
        }
    }

    /** 把该群里仍标记为 working 的成员复位成 idle。 */
    private void resetWorkingMembers(Long groupId) {
        try {
            for (TeamMember member : groupService.members(groupId)) {
                if (TeamGroupService.MEMBER_WORKING.equals(member.getStatus())) {
                    markMemberStatus(groupId, member.getRoleKey(), TeamGroupService.MEMBER_IDLE);
                }
            }
        } catch (Exception e) {
            log.warn("复位群 {} 的成员状态失败: {}", groupId, e.getMessage());
        }
    }

    /**
     * 一轮调度的主流程（在调度线程里跑）。
     *
     * <p>循环不变量：每一圈结束时，「组长的播报已入群、本批任务已收尾、计划已更新」。
     * 因此任何出口（正常结束、需要用户确认、达到批次上限、异常）都不会留下半截状态。
     */
    private void runTurn(Long groupId, String userInput, EventSink events) {
        try {
            int round = currentRound(groupId);
            int maxBatches = Math.max(1, props == null ? 20 : props.getTeamMaxStepsPerTurn());
            int maxDecisions = Math.max(maxBatches + MAX_PENDING_INPUTS, MAX_DECISIONS_PER_TURN);
            int batches = 0;
            int decisions = 0;
            int batchNo = 0;
            String pendingInput = userInput;
            // 同一成员连续失败计数：连续栽两次就说明不是运气问题，该把问题交给用户
            Map<String, Integer> failures = new LinkedHashMap<>();

            while (batches < maxBatches && decisions < maxDecisions) {
                // 用户在本轮推进过程中追加的插话：并进「用户刚说的话」，影响这一次决策。
                String supplement = drainPendingInputs(groupId);
                if (supplement != null) {
                    pendingInput = mergeInputs(pendingInput, supplement);
                    publishNotice(groupId, events, "收到你的补充，已并入当前这轮考虑。");
                }
                TeamGroup group = groupService.require(groupId);
                decisions++;
                Decision decision = decide(group, pendingInput);
                boolean firstPlan = !hasPlan(group);
                pendingInput = null;

                // 组长修正了目标/里程碑：立刻落库 + 推计划卡，让用户看到"计划变了"
                if (decision.milestones() != null && !decision.milestones().isEmpty()) {
                    TeamPlan.Plan plan = new TeamPlan.Plan(
                            StringUtils.hasText(decision.planGoal()) ? decision.planGoal() : group.getGoal(),
                            decision.milestones());
                    groupService.savePlan(groupId, plan);
                    publishPlan(groupId, plan, events, firstPlan);
                    group = groupService.require(groupId);
                }

                // 组长点名新帮手：先建人，再派活（否则下一步的 roleKey 对不上）
                if (decision.roles() != null && !decision.roles().isEmpty()) {
                    ensureRoles(groupId, group, decision.roles(), events);
                    group = groupService.require(groupId);
                }

                if (StringUtils.hasText(decision.speak())) {
                    publishManagerMessage(groupId, decision.speak(), events);
                }

                if (ACTION_FINISH.equals(decision.action())) {
                    // 用户刚又补了一句：不能当成「本轮结束」把它丢掉，继续按他的话走
                    if (hasPendingInputs(groupId)) {
                        continue;
                    }
                    log.info("群 {} 本轮调度结束（组长判定无需继续）", groupId);
                    break;
                }
                if (ACTION_ASK_USER.equals(decision.action())) {
                    // 同理：用户已经在补充说明了，就不必再问一遍
                    if (hasPendingInputs(groupId)) {
                        continue;
                    }
                    log.info("群 {} 本轮调度暂停，等待用户确认", groupId);
                    break;
                }

                List<TeamPlan.Assignment> batch = sanitizeBatch(groupId, decision.assignments(), events);
                if (batch.isEmpty()) {
                    publishNotice(groupId, events, "组长没能给出可执行的安排，本轮暂停，请补充说明后重试。");
                    break;
                }
                // 连续失败太多次的成员不再自动重试：换个说法再来第三次，只会继续空转
                List<TeamPlan.Assignment> filtered = new ArrayList<>();
                for (TeamPlan.Assignment assignment : batch) {
                    if (failures.getOrDefault(assignment.roleKey(), 0) >= MAX_SAME_MEMBER_FAILURES) {
                        publishNotice(
                                groupId,
                                events,
                                "「" + assignment.roleName() + "」已连续失败 "
                                        + MAX_SAME_MEMBER_FAILURES
                                        + " 次，先停下来等您确认，避免反复空转。");
                        continue;
                    }
                    filtered.add(assignment);
                }
                if (filtered.isEmpty()) {
                    break;
                }

                batches++;
                batchNo++;
                BatchResult result = runBatch(groupId, group, filtered, round, batchNo, batches, events);
                if (!result.failures().isEmpty()) {
                    result.failures().forEach(key -> failures.merge(key, 1, Integer::sum));
                }
                // 整批全失败：不再硬派下一批，先让用户知道卡在哪
                if (result.okCount() == 0) {
                    publishNotice(groupId, events, "这一批都没有跑通，已暂停等待您的指示。");
                    break;
                }
            }

            if (batches >= maxBatches) {
                publishNotice(groupId, events, "本轮已经连续推进 " + maxBatches + " 批，先停下等您确认。确认没问题就回复「继续」，或直接说要调整什么。");
            }
            // 收尾时仍有没被消费的插话：明说一句，别让用户以为那句补充已经生效了
            if (hasPendingInputs(groupId)) {
                publishNotice(groupId, events, "本轮已结束，你最后补充的那句话没有执行到，请重新说一次。");
            }
        } catch (Exception e) {
            log.error("群 {} 的调度失败: {}", groupId, e.getMessage(), e);
            try {
                publishNotice(groupId, events, "调度出错了：" + brief(e) + "。已保留当前进度，可重试或换个说法。");
            } catch (Exception ignored) {
                // 连提示都发不出去时只能记日志
            }
        } finally {
            runningGroups.remove(groupId);
            clearPendingInputs(groupId);
            workingSessions.remove(groupId);
            resetWorkingMembers(groupId);
            // 先清回放缓存再发 done：否则重连的客户端会重放上一轮的过程事件，看起来像「又跑了一遍」
            eventHub.clearBacklog(groupId);
            events.publish("done", Map.of("running", false));
        }
    }

    /** 该群是否已有计划（没有则本次决策要顺带做首次规划）。 */
    private boolean hasPlan(TeamGroup group) {
        return groupService.planOf(group).milestones().stream().anyMatch(m -> StringUtils.hasText(m.title()));
    }

    /** 一批并行的执行结果。 */
    private record BatchResult(int okCount, List<String> failures) {}

    /**
     * 并行跑一批任务。
     *
     * <p>关键约束：
     * <ul>
     *   <li>同一成员不会出现在同一批的两次派活里（一个会话同时只能跑一轮）；</li>
     *   <li>任何一个任务失败都不影响其它任务——它们本来就互不依赖；</li>
     *   <li>用户 stop 时整批被取消（{@code cancelRunningTasks} + 各会话 cancel）。</li>
     * </ul>
     */
    private BatchResult runBatch(
            Long groupId,
            TeamGroup group,
            List<TeamPlan.Assignment> batch,
            int round,
            int batchNo,
            int batchIndex,
            EventSink events) {
        String milestone = groupService.planOf(group).currentTitle();
        List<Future<TeamAgentRunner.Outcome>> futures = new ArrayList<>();
        List<TeamMember> runningMembers = new ArrayList<>();

        for (TeamPlan.Assignment assignment : batch) {
            TeamMember member = findEnabledMember(groupId, assignment.roleKey());
            if (member == null) {
                publishNotice(groupId, events, "「" + assignment.roleName() + "」当前没在岗，这一项先跳过。");
                continue;
            }
            String instruction =
                    StringUtils.hasText(assignment.instruction()) ? assignment.instruction() : "按你的职责，接着群里的进展把这件事推进下去。";
            TeamTask task = agentRunner.createTask(
                    groupId, round, batchNo, member.getRoleKey(), milestone, instruction, member.getSessionId());
            runningMembers.add(member);

            // 成员状态先落库再推给前端：用户能立刻看到「谁开始干活了」。
            // 落库不能省——侧栏的群列表接口读的是成员表；只推事件的话，
            // 「谁在工作」在刷新页面/换设备后就对不上了。
            markMemberStatus(groupId, member.getRoleKey(), TeamGroupService.MEMBER_WORKING);
            events.publish("member", memberPayload(member, TeamGroupService.MEMBER_WORKING));
            events.publish(
                    "task_start",
                    Map.of(
                            "taskId",
                            task.getId(),
                            "batchNo",
                            batchNo,
                            "roleKey",
                            member.getRoleKey(),
                            "roleName",
                            member.getDisplayName(),
                            "emoji",
                            member.getEmoji() == null ? "" : member.getEmoji(),
                            "milestone",
                            milestone == null ? "" : milestone,
                            "instruction",
                            instruction,
                            "index",
                            batchIndex,
                            "parallel",
                            batch.size()));

            futures.add(executor.submit(() -> executeOne(groupId, group, member, task, instruction, events)));
        }

        int okCount = 0;
        List<String> failedKeys = new ArrayList<>();
        long timeoutSeconds =
                Math.max(60, props == null ? 18000 : props.getTeamTaskTimeoutSeconds()) + BATCH_TIMEOUT_GRACE_SECONDS;
        for (int i = 0; i < futures.size(); i++) {
            TeamMember member = runningMembers.get(i);
            TeamAgentRunner.Outcome outcome;
            try {
                outcome = futures.get(i).get(timeoutSeconds, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                // 任务自身有超时并会自行收尾；走到这里说明连收尾都卡住了，兜底按失败处理
                log.warn("群 {} 成员 {} 的这批任务等待超时", groupId, member.getRoleKey());
                failTask(groupId, member, "等待结果超时");
                failedKeys.add(member.getRoleKey());
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failedKeys.add(member.getRoleKey());
                break;
            } catch (ExecutionException e) {
                log.warn("群 {} 成员 {} 的任务异常: {}", groupId, member.getRoleKey(), brief(e));
                failedKeys.add(member.getRoleKey());
                continue;
            }
            if (outcome.ok()) {
                okCount++;
            } else {
                failedKeys.add(member.getRoleKey());
            }
        }
        return new BatchResult(okCount, failedKeys);
    }

    /** 单个任务：登记工作会话 → 跑 agent → 把结论作为群消息落库并推送。 */
    private TeamAgentRunner.Outcome executeOne(
            Long groupId, TeamGroup group, TeamMember member, TeamTask task, String instruction, EventSink events) {
        List<TeamMessage> recent = messageService.list(groupId);
        List<TeamArtifact> artifacts = messageService.artifacts(groupId);
        // 登记「谁在干活」：用户此刻插话时，submit() 据此把补充注入到这些成员的会话里
        java.util.Set<Long> sessions = workingSessions.computeIfAbsent(
                groupId, k -> java.util.Collections.synchronizedSet(new java.util.HashSet<>()));
        if (member.getSessionId() != null) {
            sessions.add(member.getSessionId());
        }
        TeamAgentRunner.Outcome outcome;
        try {
            outcome = agentRunner.run(group, member, task, instruction, recent, artifacts);
        } finally {
            if (member.getSessionId() != null) {
                sessions.remove(member.getSessionId());
            }
        }

        // 成员成果作为群消息落库：这就是「每个环节用户都可见」的载体
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("taskId", outcome.task().getId());
        meta.put("batchNo", task.getBatchNo());
        meta.put("status", outcome.task().getStatus());
        meta.put("milestone", task.getMilestone());
        if (!outcome.artifacts().isEmpty()) {
            meta.put(
                    "artifacts",
                    outcome.artifacts().stream()
                            .map(a -> Map.of("id", a.getId(), "name", a.getName(), "size", a.getSizeBytes()))
                            .toList());
        }
        String content = StringUtils.hasText(outcome.content())
                ? outcome.content()
                : (outcome.ok()
                        ? "（做完了，没写结论）"
                        : "（这次没做成）" + nullToEmpty(outcome.task().getError()));
        try {
            TeamMessage agentMessage = messageService.saveAgent(
                    groupId,
                    member.getRoleKey(),
                    member.getDisplayName(),
                    content,
                    outcome.task().getId(),
                    meta);
            events.publish("message", messageService.toView(agentMessage));
        } catch (Exception e) {
            log.warn("群 {} 落库成员 {} 的结论失败: {}", groupId, member.getRoleKey(), e.getMessage());
        }
        events.publish(
                "task",
                Map.of(
                        "task",
                        agentRunner.taskView(outcome.task()),
                        "artifacts",
                        meta.getOrDefault("artifacts", List.of())));
        // 收尾状态同样要先落库：否则侧栏的小绿点会一直亮着
        String finalStatus = outcome.ok() ? TeamGroupService.MEMBER_IDLE : TeamGroupService.MEMBER_ERROR;
        markMemberStatus(groupId, member.getRoleKey(), finalStatus);
        events.publish("member", memberPayload(member, finalStatus));
        groupService.touch(groupId);
        return outcome;
    }

    /** 等待超时/异常时的兜底收尾（让任务与成员状态不至于一直挂在 running）。 */
    private void failTask(Long groupId, TeamMember member, String reason) {
        try {
            List<TeamTask> running = taskMapper.selectList(new LambdaQueryWrapper<TeamTask>()
                    .eq(TeamTask::getGroupId, groupId)
                    .eq(TeamTask::getRoleKey, member.getRoleKey())
                    .eq(TeamTask::getStatus, TeamTask.STATUS_RUNNING));
            for (TeamTask task : running) {
                agentRunner.finishTask(task, TeamTask.STATUS_FAILED, null, reason, 0);
            }
        } catch (Exception e) {
            log.warn("兜底收尾群 {} 成员 {} 的任务失败: {}", groupId, member.getRoleKey(), e.getMessage());
        }
        markMemberStatus(groupId, member.getRoleKey(), TeamGroupService.MEMBER_ERROR);
    }

    /**
     * 清洗一批派活：补齐成员名、去重同一成员、截到并行上限。
     *
     * <p>模型给的 roleKey 是它的输出，属于不可信输入：这里只做「映射到真实成员」，
     * 映射不上的直接丢弃并告知用户，绝不拿它去拼路径或会话 id。
     */
    private List<TeamPlan.Assignment> sanitizeBatch(Long groupId, List<TeamPlan.Assignment> raw, EventSink events) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<TeamMember> members = groupService.members(groupId);
        List<TeamPlan.Assignment> out = new ArrayList<>();
        java.util.Set<String> used = new java.util.HashSet<>();
        for (TeamPlan.Assignment assignment : raw) {
            TeamMember member = resolveMember(members, assignment.roleKey(), assignment.roleName());
            if (member == null || member.isManager()) {
                // 提示里要把组长实际写的那个名字带上：空着会让用户完全不知道发生了什么
                String who = StringUtils.hasText(assignment.roleName()) ? assignment.roleName() : assignment.roleKey();
                publishNotice(
                        groupId, events, "组长想安排的工作找不到对应的人（" + (StringUtils.hasText(who) ? who : "没写是谁") + "），这一项先跳过。");
                continue;
            }
            if (!member.available()) {
                publishNotice(groupId, events, "「" + member.getDisplayName() + "」当前没在岗，这一项先跳过。");
                continue;
            }
            if (!used.add(member.getRoleKey())) {
                // 同一个人在同一批里被派两次：后一次顺延没意义（他一次只能专心干一件），直接丢
                log.debug("群 {} 的批次里 {} 重复出现，已去重", groupId, member.getRoleKey());
                continue;
            }
            out.add(new TeamPlan.Assignment(
                    member.getRoleKey(),
                    member.getDisplayName(),
                    StringUtils.hasText(assignment.instruction())
                            ? assignment.instruction()
                            : "按你的职责，接着群里的进展把这件事推进下去。"));
            if (out.size() >= parallelLimit()) {
                log.info("群 {} 的一批派活超过并行上限 {}，超出部分本轮不再安排", groupId, parallelLimit());
                publishNotice(groupId, events, "这次要同时做的事超过 " + parallelLimit() + " 件，多出来的我放到下一批再做。");
                break;
            }
        }
        return out;
    }

    /**
     * 按 roleKey / 展示名 / 模板名解析到真实成员（都匹配不上返回 null）。
     *
     * <p><b>为什么要多一层"模板名"匹配</b>：实测里组长常常在同一批里既点名「研究员」（roles），
     * 又用模板 key（{@code researcher}）去派活（tasks）。成员落库的 key 是后端生成的 {@code r1}，
     * 于是这个活会匹配失败、整批被丢弃——用户看到的是「组长说要派人，然后什么都没发生」。
     * 这里把「模板 key」也当成一种可识别的名字：{@code researcher} → 「研究员」→ 匹配到成员。
     *
     * <p>注意匹配的<b>只是「派给谁」这一层</b>：无论匹配到谁，最终用的会话 id、工作区、
     * 成员 key 全部来自库里的真实成员对象，模型给的字符串永远不参与拼路径。
     */
    private TeamMember resolveMember(List<TeamMember> members, String roleKey, String roleName) {
        String key = StringUtils.hasText(roleKey) ? roleKey.trim() : "";
        if (StringUtils.hasText(key)) {
            // ① 先按成员 key（r1 / r2 / manager）匹配
            for (TeamMember member : members) {
                if (key.equalsIgnoreCase(member.getRoleKey())) {
                    return member;
                }
            }
            // ② 组长经常把"名字"直接填进 role 字段（实测很常见）：
            //    {"role":"路线研究员"} —— 这时 key 其实是展示名，按名字再找一次
            TeamMember byDisplayName = findByName(members, key);
            if (byDisplayName != null) {
                return byDisplayName;
            }
            // ③ 也可能填的是模板 key（researcher / writer …）：翻译成模板展示名再找
            String templateName =
                    TeamRoles.template(key).map(TeamRoles.Role::displayName).orElse(null);
            if (StringUtils.hasText(templateName)) {
                TeamMember byTemplate = findByName(members, templateName);
                if (byTemplate != null) {
                    return byTemplate;
                }
            }
        }
        // ④ 最后才看 roleName 字段
        if (StringUtils.hasText(roleName)) {
            return findByName(members, roleName.trim());
        }
        return null;
    }

    /** 按展示名找成员（忽略首尾空白与大小写差异）。 */
    private TeamMember findByName(List<TeamMember> members, String name) {
        for (TeamMember member : members) {
            if (name.equalsIgnoreCase(member.getDisplayName())) {
                return member;
            }
        }
        return null;
    }

    /** 组长点名的新帮手：逐个建人，并把「新增了谁」告诉用户。 */
    private void ensureRoles(Long groupId, TeamGroup group, List<TeamPlan.RoleSpec> roles, EventSink events) {
        for (TeamPlan.RoleSpec spec : roles) {
            if (spec == null || !StringUtils.hasText(spec.name())) {
                continue;
            }
            try {
                TeamMember member = groupService.addMember(group, spec);
                events.publish("member", memberPayload(member, TeamGroupService.MEMBER_IDLE));
                publishNotice(
                        groupId,
                        events,
                        "组里加了位「"
                                + member.getDisplayName()
                                + "」"
                                + (StringUtils.hasText(member.getDuty()) ? "：" + member.getDuty() : ""));
            } catch (Exception e) {
                log.warn("群 {} 新增成员 {} 失败: {}", groupId, spec.name(), e.getMessage());
                publishNotice(groupId, events, "想加「" + spec.name() + "」但没加成：" + brief(e));
            }
        }
    }

    /** 找该群启用的成员（未启用返回 null，由调用方给出明确提示而不是偷偷换人）。 */
    private TeamMember findEnabledMember(Long groupId, String roleKey) {
        try {
            TeamMember member = groupService.requireMember(groupId, roleKey);
            return member.available() ? member : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把成员状态写回成员表（best-effort）。
     *
     * <p>状态有两个消费者：群页面走 SSE 推送、侧栏走群列表接口读库。只推事件不落库时，
     * 侧栏那份就会一直是旧值（刷新页面后才"突然正确"），因此这里必须落库。
     */
    private void markMemberStatus(Long groupId, String roleKey, String status) {
        try {
            groupService.setMemberStatus(groupId, roleKey, status);
        } catch (Exception e) {
            log.warn("更新群 {} 成员 {} 状态为 {} 失败: {}", groupId, roleKey, status, e.getMessage());
        }
    }

    /** 发给群里的一条组长消息。 */
    private void publishManagerMessage(Long groupId, String speak, EventSink events) {
        try {
            TeamMessage message = messageService.saveManager(groupId, speak, null);
            events.publish("message", messageService.toView(message));
        } catch (Exception e) {
            log.warn("落库组长播报失败: {}", e.getMessage());
        }
    }

    /** 发一张计划卡（计划变了就发一张新的，用户随时能在消息流里看到最新进度）。 */
    private void publishPlan(Long groupId, TeamPlan.Plan plan, EventSink events, boolean firstPlan) {
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("plan", TeamPlanCodec.view(plan));
            meta.put("first", firstPlan);
            TeamMessage message = messageService.savePlan(groupId, TeamPlanCodec.plainText(plan), meta);
            events.publish("message", messageService.toView(message));
            events.publish("plan", TeamPlanCodec.view(plan));
        } catch (Exception e) {
            log.warn("落库计划卡失败: {}", e.getMessage());
        }
    }

    /** 发给群里的系统提示（落库为 system 消息，便于回看）。 */
    private void publishNotice(Long groupId, EventSink events, String text) {
        try {
            TeamMessage message = messageService.saveSystem(groupId, text);
            events.publish("message", messageService.toView(message));
        } catch (Exception e) {
            log.warn("落库系统提示失败: {}", e.getMessage());
            events.publish("notice", Map.of("message", text));
        }
    }

    private Map<String, Object> memberPayload(TeamMember member, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("roleKey", member.getRoleKey());
        payload.put("displayName", member.getDisplayName());
        payload.put("emoji", member.getEmoji() == null ? "" : member.getEmoji());
        payload.put("status", status);
        payload.put("duty", member.getDuty() == null ? "" : member.getDuty());
        // 会话 id 必须带上：前端收到「新帮手」事件时要立刻在侧栏第三层补一行，
        // 缺了它就只能在群页面的头像条里看到这个人，侧栏要等刷新整页才出现。
        payload.put("sessionId", member.getSessionId());
        payload.put("enabled", member.available());
        payload.put("isManager", member.isManager());
        return payload;
    }

    /** 合并「原本那句」与「中途插话」：保持用户发言顺序，并标明后者是补充说明。 */
    String mergeInputs(String first, String supplement) {
        if (!StringUtils.hasText(first)) {
            return supplement;
        }
        if (!StringUtils.hasText(supplement)) {
            return first;
        }
        return first.trim() + "\n\n【在推进过程中补充的说明】\n" + supplement.trim();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 取群的归属人 id（模型配置按用户隔离，后台链路必须显式带上它）。
     *
     * <p>历史群（user_id 为 NULL）返回 {@code null}，此时 {@code resolveEndpoint(null)}
     * 会回退到部署级 yml 配置——与升级前的行为一致，不会让老群突然调度不了。
     */
    private Long ownerOf(TeamGroup group) {
        return group == null ? null : group.getUserId();
    }

    private String brief(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * 让组长做一次调度决策。
     *
     * <p>它不是「自由聊天的 agent」，而是一次<b>带严格输出契约的结构化调用</b>：
     * 要求只返回一个 JSON（action / speak / tasks / roles / milestones）。
     * 用 JSON 而不是自然语言的原因：调度结果要被代码消费（派给谁、派什么活、能不能并行），
     * 靠正则猜自然语言必然在模型换一种说法时就失效。
     *
     * <p>解析失败时降级为「请用户补充说明」而不是抛异常：模型偶尔会多写一段解释，
     * 为此让整轮调度崩掉、用户还看不到任何提示，是更糟的结果。
     */
    private Decision decide(TeamGroup group, String pendingUserInput) {
        List<TeamMessage> history = messageService.list(group.getId());
        List<TeamTask> recentTasks = recentTasks(group.getId());
        List<TeamArtifact> artifacts = messageService.artifacts(group.getId());
        List<TeamMember> members = groupService.members(group.getId());
        TeamPlan.Plan plan = groupService.planOf(group);
        String prompt = buildDecisionPrompt(group, members, plan, history, recentTasks, artifacts, pendingUserInput);

        AtomicReference<String> contentRef = new AtomicReference<>("");
        AtomicReference<String> noticeRef = new AtomicReference<>(null);
        // 必须按群主解析端点，不能调用无参的 resolveEndpoint()。
        //
        // 无参版本等价于 resolveEndpoint(null)，而 userId 为 null 时的语义是
        // 「沿用部署级 yml 配置（DEEPSEEK_API_KEY）」——它压根不看用户在「设置-模型提供商」
        // 里配了什么。于是会出现：用户明明配置并激活了模型，单会话对话正常，
        // 一进项目群却永远提示「我这边一时连不上模型」。
        //
        // 模型配置自 user-isolation 改造后是按 user_id 隔离的，群调度属于「无登录上下文
        // 的后台链路」，必须显式把归属人传下来，否则读不到该用户自己的配置。
        DeepSeekClient.Endpoint endpoint = providerService.resolveEndpoint(ownerOf(group));
        try {
            deepSeekClient.streamChat(
                    endpoint,
                    List.of(Map.of("role", "user", "content", prompt)),
                    null,
                    delta -> {
                        if (delta.content() != null) {
                            contentRef.set(contentRef.get() + delta.content());
                        }
                    },
                    call -> {},
                    usage -> {},
                    noticeRef::set,
                    null);
        } catch (Exception e) {
            log.warn("群 {} 的调度决策调用失败: {}", group.getId(), brief(e));
            return new Decision(
                    ACTION_ASK_USER, List.of(), List.of(), List.of(), null, "我这边一时连不上模型（" + brief(e) + "），稍等一下再试试？");
        }
        return parseDecision(contentRef.get());
    }

    /** 拼决策请求：群目标 + 当前计划 + 成员 + 最近消息 + 任务结论 + 产物清单 + 输出契约。 */
    private String buildDecisionPrompt(
            TeamGroup group,
            List<TeamMember> members,
            TeamPlan.Plan plan,
            List<TeamMessage> history,
            List<TeamTask> recentTasks,
            List<TeamArtifact> artifacts,
            String pendingUserInput) {
        StringBuilder sb = new StringBuilder();
        sb.append(TeamRoles.MANAGER_ROLE.prompt()).append("\n\n");
        sb.append("========== 这个群 ==========\n");
        sb.append("标题：")
                .append(StringUtils.hasText(group.getTitle()) ? group.getTitle() : "未命名任务")
                .append('\n');
        if (StringUtils.hasText(group.getGoal())) {
            sb.append("目标：").append(group.getGoal()).append('\n');
        }

        sb.append("\n========== 当前计划 ==========\n");
        if (plan.milestones().isEmpty()) {
            sb.append("（还没有计划。请在这次输出里给出 milestones，2~6 个，用用户能看懂的说法）\n");
        } else {
            if (StringUtils.hasText(plan.goal())) {
                sb.append("目标：").append(plan.goal()).append('\n');
            }
            for (TeamPlan.Milestone m : plan.milestones()) {
                sb.append("- [")
                        .append(
                                switch (m.status()) {
                                    case TeamPlan.MILESTONE_DONE -> "已完成";
                                    case TeamPlan.MILESTONE_DOING -> "进行中";
                                    default -> "待办";
                                })
                        .append("] ")
                        .append(m.title())
                        .append('\n');
            }
            sb.append("（当前这一步：").append(plan.currentTitle()).append("）\n");
            sb.append("如果进展让计划该变了（某步跳过/合并/新增），在 milestones 里给出完整的新计划；").append("计划没变就不要输出 milestones 字段。\n");
        }

        sb.append("\n========== 组里的人 ==========\n");
        List<TeamMember> workers = members.stream().filter(m -> !m.isManager()).toList();
        if (workers.isEmpty()) {
            sb.append("（还没有帮手）\n");
        }
        for (TeamMember m : workers) {
            sb.append("- ")
                    .append(m.getRoleKey())
                    .append("（")
                    .append(m.getDisplayName())
                    .append("，")
                    .append(m.available() ? "在岗" : "已停用")
                    .append("，")
                    .append(statusLabel(m.getStatus()))
                    .append("）：")
                    .append(m.getDuty() == null ? "" : m.getDuty())
                    .append('\n');
        }

        sb.append("\n========== 关于派人 ==========\n");
        sb.append("派活时 tasks[].role 填上面列出的成员 key（例如 r1），或者直接填成员的名字。\n");
        sb.append("如果缺某种能力，可以在 roles 里新增帮手（最多 ")
                .append(TeamRoles.MAX_ROLES)
                .append(" 个）。常见角色参考：\n")
                .append(TeamRoles.templateHint());
        sb.append("注意：新建的人会在你这次输出之后才入组，key 由系统分配，").append("所以<b>新增帮手的同一批里，请用他的名字（roles[].name）去派活，不要猜他的 key</b>。\n");
        sb.append("更省事的做法是分两步：这次只点名新增人手，下一次决策再给他们派活。\n");
        sb.append("但别为了凑人而加人：现有的人能干就别新增。\n");
        sb.append("一次最多同时派 ").append(parallelLimit()).append(" 个任务；只有彼此不依赖的才能放在同一批。\n");

        if (pendingUserInput != null) {
            sb.append("\n========== 用户刚说的话 ==========\n")
                    .append(pendingUserInput)
                    .append('\n');
        }

        sb.append("\n========== 最近群聊 ==========\n");
        int keep = Math.max(5, props == null ? 200 : props.getTeamContextMessages());
        int from = Math.max(0, history.size() - keep);
        if (history.isEmpty()) {
            sb.append("（暂无）\n");
        }
        for (int i = from; i < history.size(); i++) {
            TeamMessage m = history.get(i);
            // 计划卡在决策上下文里没有增量信息（上面已完整列出），跳过以免重复占篇幅
            if (TeamMessage.ROLE_PLAN.equals(m.getRole())) {
                continue;
            }
            sb.append('[')
                    .append(speakerLabelOf(m, members))
                    .append("] ")
                    .append(clip(m.getContent(), 1200))
                    .append('\n');
        }

        if (!recentTasks.isEmpty()) {
            sb.append("\n========== 最近派出去的事 ==========\n");
            for (TeamTask task : recentTasks) {
                sb.append("- ")
                        .append(memberLabel(members, task.getRoleKey()))
                        .append("（")
                        .append(statusLabelOfTask(task.getStatus()))
                        .append("）");
                if (StringUtils.hasText(task.getError())) {
                    sb.append(" 没做成：").append(clip(task.getError(), 300));
                } else if (StringUtils.hasText(task.getSummary())) {
                    sb.append(" 结果：").append(clip(task.getSummary(), RESULT_CONTEXT_CHARS));
                }
                sb.append('\n');
            }
        }

        if (!artifacts.isEmpty()) {
            sb.append("\n========== 工作目录里已有的成果 ==========\n");
            int limit = Math.min(artifacts.size(), 30);
            for (int i = 0; i < limit; i++) {
                sb.append("- ").append(artifacts.get(i).getName()).append('\n');
            }
        }

        sb.append("\n========== 输出要求 ==========\n");
        sb.append("只输出一个 JSON 对象，不要用 markdown 代码块包裹，不要输出任何额外文字：\n");
        sb.append("{\"thought\":\"你的内部判断\",\"speak\":\"要发到群里给用户看的话\",")
                .append("\"action\":\"assign|ask_user|finish\",\"tasks\":[{\"role\":\"r1\",\"instruction\":\"具体安排\"}],")
                .append("\"roles\":[{\"name\":\"角色名\",\"emoji\":\"🙋\",\"duty\":\"一句话职责\",\"prompt\":\"工作要点\"}],")
                .append("\"milestones\":[{\"title\":\"一步\",\"status\":\"todo|doing|done\"}],\"goal\":\"目标\"}\n\n");
        sb.append("规则：\n");
        sb.append("1. action=assign 时 tasks 至少一项；role 用上面列出的 roleKey。\n");
        sb.append("2. 只有互不依赖的事才放进同一批 tasks（会同时开跑）；有先后的必须分两次输出。\n");
        sb.append("3. 同一个 role 不要在同一批 tasks 里出现两次。\n");
        sb.append("4. 缺人时才用 roles 新增，新增的人会在下一批才能派活。\n");
        sb.append("5. action=ask_user 用于信息不足或需要用户拍板，此时 speak 必须写清你要问什么。\n");
        sb.append("6. action=finish 用于这轮确实无事可做（闲聊、或已交付完成）。\n");
        sb.append("7. speak 要像同事在群里说话：说清「拿到了什么、下一步干嘛」，别念阶段名。\n");
        return sb.toString();
    }

    /** 最近的若干条任务（含失败原因与结论摘要），按 id 倒序取后正序返回。 */
    private List<TeamTask> recentTasks(Long groupId) {
        try {
            List<TeamTask> desc = taskMapper.selectList(new LambdaQueryWrapper<TeamTask>()
                    .eq(TeamTask::getGroupId, groupId)
                    .orderByDesc(TeamTask::getId)
                    .last("LIMIT 8"));
            List<TeamTask> asc = new ArrayList<>(desc);
            java.util.Collections.reverse(asc);
            return asc;
        } catch (Exception e) {
            log.warn("读取群 {} 的最近任务失败: {}", groupId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 解析组长返回的 JSON 决策。
     *
     * <p>容错三处：模型可能把 JSON 包在 ```json 代码块里；可能在 JSON 前后加解释；
     * 可能漏字段。因此先剥代码块、再截取第一个 { 到最后一个 }、缺字段时按语义兜底。
     */
    Decision parseDecision(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return new Decision(ACTION_ASK_USER, List.of(), List.of(), List.of(), null, "我这边没想出下一步，能再补充一点吗？");
        }
        // 剥掉 markdown 代码块围栏
        if (text.startsWith("```")) {
            int firstLineEnd = text.indexOf('\n');
            if (firstLineEnd > 0) {
                text = text.substring(firstLineEnd + 1);
            }
            int fence = text.lastIndexOf("```");
            if (fence >= 0) {
                text = text.substring(0, fence);
            }
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            // 完全没有 JSON：把整段当作对用户说的话，并按「需要用户确认」处理（保守）
            return new Decision(ACTION_ASK_USER, List.of(), List.of(), List.of(), null, text);
        }
        try {
            JsonNode node = objectMapper.readTree(text.substring(start, end + 1));
            String action = textOf(node, "action").toLowerCase(java.util.Locale.ROOT);
            if (!ACTION_ASSIGN.equals(action) && !ACTION_ASK_USER.equals(action) && !ACTION_FINISH.equals(action)) {
                action = ACTION_ASK_USER;
            }
            String speak = textOf(node, "speak");
            List<TeamPlan.Assignment> assignments = TeamPlan.parseAssignments(node.get("tasks"));
            // 兼容早期写法：单个 role/instruction 字段
            if (assignments.isEmpty()) {
                String role = textOf(node, "role");
                if (StringUtils.hasText(role)) {
                    assignments = List.of(new TeamPlan.Assignment(role, "", textOf(node, "instruction")));
                }
            }
            List<TeamPlan.RoleSpec> roles = TeamPlan.parseRoles(node.get("roles"));
            List<TeamPlan.Milestone> milestones = TeamPlan.parseMilestones(node.get("milestones"));
            String goal = textOf(node, "goal");
            if (ACTION_ASSIGN.equals(action) && assignments.isEmpty()) {
                // 说要派活却没给具体安排：按「需要用户确认」处理，避免盲目派给某个默认角色
                return new Decision(ACTION_ASK_USER, List.of(), roles, milestones, goal, speak);
            }
            return new Decision(action, assignments, roles, milestones, goal, speak);
        } catch (Exception e) {
            log.warn("解析调度决策失败，按需要用户确认处理: {}", e.getMessage());
            return new Decision(ACTION_ASK_USER, List.of(), List.of(), List.of(), null, text);
        }
    }

    private String textOf(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asText();
    }

    /** 消息发言人的展示标签。 */
    private String speakerLabelOf(TeamMessage m, List<TeamMember> members) {
        String role = m.getRole() == null ? "" : m.getRole();
        return switch (role) {
            case TeamMessage.ROLE_USER -> "用户";
            case TeamMessage.ROLE_MANAGER -> "组长";
            case TeamMessage.ROLE_AGENT -> StringUtils.hasText(m.getSenderName())
                    ? m.getSenderName()
                    : memberLabel(members, m.getSenderRoleKey());
            default -> "系统";
        };
    }

    /** 成员展示名（找不到时退回 key）。 */
    private String memberLabel(List<TeamMember> members, String roleKey) {
        if (!StringUtils.hasText(roleKey)) {
            return "成员";
        }
        if (TeamRoles.MANAGER.equals(roleKey)) {
            return TeamRoles.MANAGER_ROLE.displayName();
        }
        for (TeamMember member : members) {
            if (roleKey.equals(member.getRoleKey())) {
                return member.getDisplayName();
            }
        }
        return roleKey;
    }

    private String statusLabel(String status) {
        if (TeamGroupService.MEMBER_WORKING.equals(status)) {
            return "正在忙";
        }
        if (TeamGroupService.MEMBER_ERROR.equals(status)) {
            return "上次没做成";
        }
        return "空闲";
    }

    private String statusLabelOfTask(String status) {
        return switch (status == null ? "" : status) {
            case TeamTask.STATUS_DONE -> "做完了";
            case TeamTask.STATUS_FAILED -> "没做成";
            case TeamTask.STATUS_CANCELLED -> "被取消";
            case TeamTask.STATUS_RUNNING -> "正在做";
            default -> "排着";
        };
    }

    /** 按字符上限截断（保留头部，尾部标注省略）。 */
    private String clip(String content, int maxChars) {
        if (content == null) {
            return "";
        }
        String text = content.trim();
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "…（已截断）";
    }
}
