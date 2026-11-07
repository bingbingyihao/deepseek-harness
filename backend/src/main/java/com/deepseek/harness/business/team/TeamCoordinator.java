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
import com.deepseek.harness.business.team.TeamRoles.Role;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 核心调度器：项目群的大脑。
 *
 * <p>一条用户消息进来后的流程：
 * <ol>
 *   <li>落用户消息；
 *   <li>循环「决策 → 派活 → 收敛」，每轮都问一次项目经理「下一步该谁上」，派给它，等它交活；
 *   <li>直到项目经理判断「该问用户」或「本轮结束」，或达到单轮环节上限。
 * </ol>
 *
 * <p><b>为什么每次重新决策，而不是一次性规划全流程</b>：真实项目的下一步强依赖上一步的结果
 * （测试发现缺陷就该回编码，而不是继续部署）。每步重新决策能让调度看到最新产出；
 * 一次性规划必然在第一次偏离计划后就失去意义。
 * <p><b>防跑飞的三道闸</b>：单轮环节上限、单任务超时（在 runner 内）、
 * 同一角色连续失败超过阈值后不再自动重试（改为把问题摊给用户）。目的都是不让项目
 * 在无人确认的情况下无声地跑偏很远。
 *
 * <p><b>用户可以随时插话</b>：一轮调度跑十几分钟是常态，此时不该把用户锁在门外。
 * 进行中发来的消息不当错误，而是「插话」——落库并推给前端，同时注入正在干活的角色会话，
 * 并排进队列由下一次决策消费（见 {@link #submit}）。这与普通会话的生成中补充说明语义一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamCoordinator {

    /** 决策动作：派活。 */
    private static final String ACTION_ASSIGN = "assign";

    /** 决策动作：需要用户拍板，本轮到此为止。 */
    private static final String ACTION_ASK_USER = "ask_user";

    /** 决策动作：本轮结束。 */
    private static final String ACTION_FINISH = "finish";

    /** 一轮调度最多决策次数（防止「追问 → 回答 → 再追问」自己绕圈）。 */
    private static final int MAX_DECISIONS_PER_TURN = 12;

    /** 角色结论进调度上下文时的截断长度（不把整篇设计文档塞进决策请求）。 */
    private static final int RESULT_CONTEXT_CHARS = 2000;

    /** 同一角色连续失败达到该次数后，不再自动重试，改为把问题摊给用户。 */
    private static final int MAX_SAME_ROLE_FAILURES = 2;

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

    /**
     * 单轮调度期间允许排队等待消费的插话条数上限。
     *
     * <p>与普通会话的 {@code MAX_SUPPLEMENTS_PER_RUN} 同理：插话会进模型上下文，
     * 无限追加既撑上下文，也容易让一轮任务永远收敛不了。
     */
    private static final int MAX_PENDING_INPUTS = 20;

    /** 受理结果：开启新一轮调度。 */
    public static final String MODE_STARTED = "started";

    /** 受理结果：插进了正在跑的那一轮（不新开一轮）。 */
    public static final String MODE_SUPPLEMENT = "supplement";

    /** 群 → 是否在跑调度（同一群同时只允许一次调度，避免两条指令交叉派活）。 */
    private final Map<Long, Boolean> runningGroups = new ConcurrentHashMap<>();

    /**
     * 群 → 用户在调度进行中追加的插话（待调度器下一次决策时消费）。
     *
     * <p><b>为什么要有这个队列，而不是像早期实现那样直接 409 拒绝</b>：项目群一轮调度可能跑十几分钟，
     * 用户看着 agent 跑偏、想说「先别部署，先把登录补上」是常态。普通会话早就支持生成中插话
     * （见 {@code ChatStreamService#supplement}），项目群却把用户锁在门外，交互上说不通。
     *
     * <p>插话同时走两条路：① 注入正在干活的角色会话，它若正处在两轮模型调用之间，下一次调用就能看到；
     * ② 进本队列，由调度器在下一次决策时并进「用户刚说的话」，影响「下一步派给谁」。
     * 两条路都不修改正在进行的这次模型调用，避免破坏 tool_calls 与 tool 结果的配对关系。
     */
    private final Map<Long, ConcurrentLinkedQueue<String>> pendingInputs = new ConcurrentHashMap<>();

    /**
     * 群 → 当前正在干活的角色会话 id。
     *
     * <p>只用于把插话注入到「真正在跑的那个 agent」，不作为权限或状态来源：
     * 「谁在跑」仍由 {@link #runningGroups} 与任务表决定。
     */
    private final Map<Long, Long> workingSessions = new ConcurrentHashMap<>();

    /** 调度执行线程池：项目群数量级很小（通常个位数），4 个线程足够且能防堆线程。 */
    private final ExecutorService executor = Executors.newFixedThreadPool(4, threadFactory());

    private static ThreadFactory threadFactory() {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, "team-coordinator-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    /** 事件发布口（由 SSE 广播实现注入）。 */
    @FunctionalInterface
    public interface EventSink {
        void publish(String name, Object data);
    }

    /** 项目经理的一次调度决策。 */
    public record Decision(String action, String roleKey, String instruction, String speak, String stage) {}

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
     *   <li>群里已有调度在跑：<b>不当成错误</b>，而是当「插话」处理——消息照常落库并推给前端，
     *       同时注入正在干活的角色会话、并排进调度队列，影响它下一次决策与下一次模型调用。</li>
     * </ul>
     *
     * <p>异步的原因与单会话对话一致：一轮调度可能跑十几分钟，同步接口会先被网关超时掐断。
     * 过程通过事件推给前端，用户关掉页面也不影响它跑完。
     *
     * @return {@link #MODE_STARTED}（开启新一轮）或 {@link #MODE_SUPPLEMENT}（插进了进行中的那一轮）
     */
    public String submit(Long groupId, String content, EventSink events) {
        TeamGroup group = groupService.require(groupId);
        if (TeamGroupService.STATUS_ARCHIVED.equals(group.getStatus())) {
            throw new BizException(400, "该项目群已封存，请先解封再继续");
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
                // 先入队再广播，保证「用户看到自己发出去了」与「调度一定会看到」这两件事都不落空。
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
            injectToWorkingAgent(groupId, content);
            log.info("项目群 {} 已有调度在跑，用户消息按插话处理", groupId);
            return MODE_SUPPLEMENT;
        }
        try {
            executor.execute(() -> runTurn(groupId, content, events));
        } catch (RuntimeException e) {
            runningGroups.remove(groupId);
            log.error("项目群 {} 的调度任务提交失败: {}", groupId, e.getMessage(), e);
            throw new BizException(503, "服务正在关闭或繁忙，请稍后重试");
        }
        return MODE_STARTED;
    }

    /**
     * 插话入队（超过上限时丢弃最早的一条：宁可少听一句，也不让上下文无限膨胀）。
     *
     * <p>包内可见（而非 private）以便同包单测直接驱动该行为（见 TeamCoordinatorSupplementTest）。
     */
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

    /**
     * 取走并清空当前排队的插话（调度器在每次决策前调用）。
     *
     * @return 按用户发言顺序拼接的插话文本；无插话时返回 null
     */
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

    /** 清空该群的插话队列（新一轮开始、停止、结束时都调用，避免串到下一轮）。 */
    void clearPendingInputs(Long groupId) {
        ConcurrentLinkedQueue<String> queue = pendingInputs.get(groupId);
        if (queue != null) {
            queue.clear();
        }
    }

    /**
     * 把插话注入正在干活的角色会话（走 {@code ChatStreamService#supplement}）。
     *
     * <p>best-effort：注入失败不影响主流程，因为这条插话已经排进调度队列，
     * 最迟在下一次决策时仍会被看到。这里不做重试，避免插话本身变成一个新的失败点。
     */
    private void injectToWorkingAgent(Long groupId, String content) {
        Long sessionId = workingSessions.get(groupId);
        if (sessionId == null || !StringUtils.hasText(content)) {
            return;
        }
        try {
            int applied = chatStreamService.supplement(sessionId, content);
            if (applied > 0) {
                log.info("项目群 {} 的插话已注入角色会话 {}", groupId, sessionId);
            }
        } catch (Exception e) {
            // 超出单轮插话上限、或该角色刚刚结束：都属正常情形，交给调度队列兜住
            log.debug("项目群 {} 的插话注入角色会话 {} 未成功（{}），已转入调度队列", groupId, sessionId, e.getMessage());
        }
    }

    /**
     * 停止该群正在进行的调度。
     *
     * <p>做三件事：摘下运行标记（让下一轮可启动）、取消正在干活的角色 agent、
     * 把仍显示「执行中」的任务标记为已取消。已落库的消息与产物一律不动——
     * 停的是「继续干活」，不是「撤回已经做出来的东西」。
     */
    public boolean stop(Long groupId) {
        boolean wasRunning = runningGroups.remove(groupId) != null;
        for (TeamMember member : groupService.members(groupId)) {
            if (member.getSessionId() != null && !TeamRoles.MANAGER.equals(member.getRoleKey())) {
                try {
                    chatStreamService.cancel(member.getSessionId());
                } catch (Exception e) {
                    log.warn("停止项目群 {} 的角色 {} 失败: {}", groupId, member.getRoleKey(), e.getMessage());
                }
            }
        }
        // 停止即丢弃排队中的插话：它们属于「这一轮」，下一轮该由用户重新组织一句完整的话；
        // 留着会让用户下次发言时莫名多出一堆旧要求
        clearPendingInputs(groupId);
        workingSessions.remove(groupId);
        cancelRunningTasks(groupId);
        // 被中断的那一步不会再走到收尾分支，这里主动把 working 复位：
        // 否则侧栏的小绿点会一直亮着，直到下一次刷新列表才熄灭
        for (TeamMember member : groupService.members(groupId)) {
            if (TeamGroupService.MEMBER_WORKING.equals(member.getStatus())) {
                markMemberStatus(groupId, member.getRoleKey(), TeamGroupService.MEMBER_IDLE);
            }
        }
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
            log.warn("统计项目群 {} 的迭代轮次失败，按第 1 轮处理: {}", groupId, e.getMessage());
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
            log.warn("回填项目群 {} 的取消状态失败: {}", groupId, e.getMessage());
        }
    }

    /**
     * 一轮调度的主流程（在调度线程里跑）。
     *
     * <p>循环不变量：每一圈结束时，「项目经理的播报已入群、任务已收尾、阶段已更新」。
     * 因此任何出口（正常结束、需要用户确认、达到环节上限、异常）都不会留下半截状态。
     */
    private void runTurn(Long groupId, String userInput, EventSink events) {
        try {
            int round = currentRound(groupId);
            int maxSteps = Math.max(1, props.getTeamMaxStepsPerTurn());
            // 决策次数另设上限：插话会让同一轮多决策几次，只用 maxSteps 兜不住
            // （steps 只在真正派活时自增，光问不派会绕圈）
            int maxDecisions = Math.max(maxSteps + MAX_PENDING_INPUTS, MAX_DECISIONS_PER_TURN);
            int steps = 0;
            int decisions = 0;
            String pendingInput = userInput;
            // 同一角色连续失败计数：连续栽两次就说明不是运气问题，该把问题交给用户
            Map<String, Integer> failures = new LinkedHashMap<>();

            while (steps < maxSteps && decisions < maxDecisions) {
                // 用户在本轮推进过程中追加的插话：并进「用户刚说的话」，影响这一次决策。
                // 放在决策之前取，是为了让「下一步派给谁」立刻反映用户的最新意图。
                String supplement = drainPendingInputs(groupId);
                if (supplement != null) {
                    pendingInput = mergeInputs(pendingInput, supplement);
                    publishNotice(groupId, events, "收到你的补充，已并入当前这轮考虑。");
                }
                TeamGroup group = groupService.require(groupId);
                decisions++;
                Decision decision = decide(group, pendingInput);
                pendingInput = null;

                if (StringUtils.hasText(decision.speak())) {
                    publishManagerMessage(groupId, decision.speak(), events);
                }
                if (StringUtils.hasText(decision.stage()) && !decision.stage().equals(group.getCurrentStage())) {
                    groupService.updateStage(groupId, decision.stage());
                    events.publish("stage", stagePayload(groupService.require(groupId)));
                }

                if (ACTION_FINISH.equals(decision.action())) {
                    // 用户刚又补了一句：不能当成「本轮结束」把它丢掉，继续按他的话走
                    if (hasPendingInputs(groupId)) {
                        continue;
                    }
                    log.info("项目群 {} 本轮调度结束（项目经理判定无需继续）", groupId);
                    break;
                }
                if (ACTION_ASK_USER.equals(decision.action())) {
                    // 同理：用户已经在补充说明了，就不必再问一遍
                    if (hasPendingInputs(groupId)) {
                        continue;
                    }
                    log.info("项目群 {} 本轮调度暂停，等待用户确认", groupId);
                    break;
                }

                Role role = TeamRoles.find(decision.roleKey()).orElse(null);
                if (role == null || role.isManager()) {
                    // 项目经理不该给自己派活；角色不存在说明模型输出了幻觉角色名
                    publishNotice(groupId, events, "调度给出的角色无法识别（" + decision.roleKey() + "），本轮暂停，请补充说明后重试。");
                    break;
                }
                TeamMember member = findEnabledMember(groupId, role.roleKey());
                if (member == null) {
                    publishNotice(groupId, events, "「" + role.displayName() + "」当前未启用，无法派活。可在群设置里启用它后重试。");
                    break;
                }
                if (steps > 0 && failures.getOrDefault(role.roleKey(), 0) >= MAX_SAME_ROLE_FAILURES) {
                    publishNotice(
                            groupId,
                            events,
                            "「" + role.displayName() + "」已连续失败 " + MAX_SAME_ROLE_FAILURES + " 次，先停下来等您确认，避免反复空转。");
                    break;
                }

                steps++;
                boolean stepOk = runOneStep(groupId, group, role, member, decision, round, events);

                if (!stepOk) {
                    failures.merge(role.roleKey(), 1, Integer::sum);
                    // 失败后不再硬派下一个角色：先让用户知道卡在哪
                    publishNotice(groupId, events, "「" + role.displayName() + "」这一步没跑通，已暂停等待您的指示。");
                    break;
                }
            }

            if (steps >= maxSteps) {
                publishNotice(groupId, events, "本轮已连续推进 " + maxSteps + " 个环节，先停下等您确认。确认没问题就回复「继续」，" + "或直接说要调整什么。");
            }
            // 收尾时仍有没被消费的插话（多发生在"某一步失败就中止"的路径上）：
            // 明说一句，别让用户以为那句补充已经生效了
            if (hasPendingInputs(groupId)) {
                publishNotice(groupId, events, "本轮已结束，你最后补充的那句话没有执行到，请重新说一次。");
            }
        } catch (Exception e) {
            log.error("项目群 {} 的调度失败: {}", groupId, e.getMessage(), e);
            try {
                publishNotice(groupId, events, "调度出错了：" + brief(e) + "。已保留当前进度，可重试或换个说法。");
            } catch (Exception ignored) {
                // 连提示都发不出去时只能记日志
            }
        } finally {
            runningGroups.remove(groupId);
            // 队列与「谁在干活」都属于本轮，必须随本轮一起清掉：留下会让下一轮莫名多出旧要求
            clearPendingInputs(groupId);
            workingSessions.remove(groupId);
            // 兜底复位成员状态：正常路径已在每步收尾时置回 idle，这里覆盖「抛异常提前退出」
            // 这类跳过了收尾分支的情况，避免侧栏的小绿点一直亮着不走
            resetWorkingMembers(groupId);
            // 先清回放缓存再发 done：否则重连的客户端会重放上一轮的过程事件，看起来像「又跑了一遍」
            eventHub.clearBacklog(groupId);
            events.publish("done", Map.of("running", false));
        }
    }

    /**
     * 把该群里仍标记为 working 的成员复位成 idle。
     *
     * <p>只动「仍然 working」的那些：已经收尾成 idle/error 的成员不再改写，
     * 以免把上一步真实的失败结果（error）抹成 idle。
     */
    private void resetWorkingMembers(Long groupId) {
        try {
            for (TeamMember member : groupService.members(groupId)) {
                if (TeamGroupService.MEMBER_WORKING.equals(member.getStatus())) {
                    markMemberStatus(groupId, member.getRoleKey(), TeamGroupService.MEMBER_IDLE);
                }
            }
        } catch (Exception e) {
            log.warn("复位项目群 {} 的成员状态失败: {}", groupId, e.getMessage());
        }
    }

    /** 队列里是否还有待消费的插话。 */
    boolean hasPendingInputs(Long groupId) {
        ConcurrentLinkedQueue<String> queue = pendingInputs.get(groupId);
        return queue != null && !queue.isEmpty();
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

    /** 执行一个环节：落进度事件 → 跑 agent → 落成果消息；返回该环节是否成功。 */
    private boolean runOneStep(
            Long groupId,
            TeamGroup group,
            Role role,
            TeamMember member,
            Decision decision,
            int round,
            EventSink events) {
        String instruction =
                StringUtils.hasText(decision.instruction()) ? decision.instruction() : "请按你的角色职责，基于群里的上下文继续推进当前环节。";

        // 成员状态先落库再推给前端：用户能立刻看到「谁开始干活了」，而不是盯着不动的界面。
        // 落库这一步不能省——侧栏的群列表接口读的是成员表；只推事件的话，
        // 「谁在工作」在刷新页面/换设备后就对不上了。
        markMemberStatus(groupId, role.roleKey(), TeamGroupService.MEMBER_WORKING);
        events.publish("member", memberPayload(member, role, TeamGroupService.MEMBER_WORKING));
        events.publish(
                "task_start",
                Map.of(
                        "roleKey", role.roleKey(),
                        "roleName", role.displayName(),
                        "stage", role.stage(),
                        "stageLabel", TeamMessageService.stageLabel(role.stage()),
                        "instruction", instruction));

        List<TeamMessage> recent = messageService.list(groupId);
        List<TeamArtifact> artifacts = messageService.artifacts(groupId);
        // 登记「谁在干活」：用户此刻插话时，submit() 据此把补充注入到这个角色的会话里，
        // 而不是只能等下一次决策才发现
        if (member.getSessionId() != null) {
            workingSessions.put(groupId, member.getSessionId());
        }
        TeamAgentRunner.Outcome outcome;
        try {
            outcome = agentRunner.run(group, role, member, decision.stage(), round, instruction, recent, artifacts);
        } finally {
            workingSessions.remove(groupId);
        }

        // 角色成果作为群消息落库：这就是「每个环节用户都可见」的载体
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("taskId", outcome.task().getId());
        meta.put("status", outcome.task().getStatus());
        meta.put("stage", decision.stage());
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
                        ? "（已完成，未返回文字结论）"
                        : "（执行失败）" + nullToEmpty(outcome.task().getError()));
        TeamMessage agentMessage = messageService.saveAgent(
                groupId,
                role.roleKey(),
                role.displayName(),
                content,
                outcome.task().getId(),
                meta);
        events.publish("message", messageService.toView(agentMessage));
        events.publish(
                "task",
                Map.of(
                        "task",
                        agentRunner.taskView(outcome.task()),
                        "artifacts",
                        meta.getOrDefault("artifacts", List.of())));
        // 收尾状态同样要先落库：否则侧栏的小绿点会一直亮着，
        // 直到下一次刷新列表才熄灭——那正是「进度看起来不动」的由来。
        String finalStatus = outcome.ok() ? TeamGroupService.MEMBER_IDLE : TeamGroupService.MEMBER_ERROR;
        markMemberStatus(groupId, role.roleKey(), finalStatus);
        events.publish("member", memberPayload(member, role, finalStatus));
        groupService.touch(groupId);
        return outcome.ok();
    }

    /**
     * 把成员状态写回成员表（best-effort）。
     *
     * <p>状态有两个消费者：群页面走 SSE 推送、侧栏走群列表接口读库。只推事件不落库时，
     * 侧栏那份就会一直是旧值（刷新页面后才"突然正确"），因此这里必须落库。
     *
     * <p>失败只记日志：状态只是展示用的附加信息，写失败不该让整轮调度中断。
     */
    private void markMemberStatus(Long groupId, String roleKey, String status) {
        try {
            groupService.setMemberStatus(groupId, roleKey, status);
        } catch (Exception e) {
            log.warn("更新项目群 {} 成员 {} 状态为 {} 失败: {}", groupId, roleKey, status, e.getMessage());
        }
    }

    /** 发给群里的一条项目经理消息。 */
    private void publishManagerMessage(Long groupId, String speak, EventSink events) {
        try {
            TeamMessage message = messageService.saveManager(groupId, speak, null);
            events.publish("message", messageService.toView(message));
        } catch (Exception e) {
            log.warn("落库项目经理播报失败: {}", e.getMessage());
        }
    }

    /** 发给群里的系统提示（不落库为 agent 消息，但仍落库为 system 消息便于回看）。 */
    private void publishNotice(Long groupId, EventSink events, String text) {
        try {
            TeamMessage message = messageService.saveSystem(groupId, text);
            events.publish("message", messageService.toView(message));
        } catch (Exception e) {
            log.warn("落库系统提示失败: {}", e.getMessage());
            events.publish("notice", Map.of("message", text));
        }
    }

    /** 找该群启用的成员（未启用返回 null，由调用方给出明确提示而不是偷偷换人）。 */
    private TeamMember findEnabledMember(Long groupId, String roleKey) {
        TeamMember member = groupService.requireMember(groupId, roleKey);
        return member.available() ? member : null;
    }

    private Map<String, Object> memberPayload(TeamMember member, Role role, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("roleKey", role.roleKey());
        payload.put("displayName", role.displayName());
        payload.put("emoji", role.emoji());
        payload.put("status", status);
        payload.put("duty", role.duty());
        payload.put("enabled", member.available());
        return payload;
    }

    private Map<String, Object> stagePayload(TeamGroup group) {
        return Map.of(
                "stage",
                group.getCurrentStage() == null ? "" : group.getCurrentStage(),
                "label",
                TeamMessageService.stageLabel(group.getCurrentStage()));
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String brief(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * 让项目经理做一次调度决策。
     *
     * <p>它不是「自由聊天的 agent」，而是一次<b>带严格输出契约的结构化调用</b>：
     * 要求只返回一个 JSON（action / role / instruction / speak / stage）。
     * 用 JSON 而不是自然语言的原因：调度结果要被代码消费（派给谁、派什么活），
     * 靠正则猜自然语言必然在模型换一种说法时就失效。
     *
     * <p>解析失败时降级为「请用户补充说明」而不是抛异常：模型偶尔会多写一段解释，
     * 为此让整轮调度崩掉、用户还看不到任何提示，是更糟的结果。
     */
    private Decision decide(TeamGroup group, String pendingUserInput) {
        List<TeamMessage> history = messageService.list(group.getId());
        List<TeamTask> recentTasks = recentTasks(group.getId());
        List<TeamArtifact> artifacts = messageService.artifacts(group.getId());
        String prompt = buildDecisionPrompt(group, history, recentTasks, artifacts, pendingUserInput);

        AtomicReference<String> contentRef = new AtomicReference<>("");
        AtomicReference<String> noticeRef = new AtomicReference<>(null);
        DeepSeekClient.Endpoint endpoint = providerService.resolveEndpoint();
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
            log.warn("项目群 {} 的调度决策调用失败: {}", group.getId(), brief(e));
            return new Decision(ACTION_ASK_USER, null, null, "调度时没能连上模型（" + brief(e) + "），请稍后重试。", null);
        }
        return parseDecision(contentRef.get());
    }

    /** 拼决策请求：群目标 + 阶段 + 成员状态 + 最近消息 + 最近任务结论 + 产物清单 + 输出契约。 */
    private String buildDecisionPrompt(
            TeamGroup group,
            List<TeamMessage> history,
            List<TeamTask> recentTasks,
            List<TeamArtifact> artifacts,
            String pendingUserInput) {
        StringBuilder sb = new StringBuilder();
        sb.append(TeamRoles.MANAGER_ROLE.prompt()).append("\n\n");
        sb.append("========== 当前项目 ==========\n");
        sb.append("标题：")
                .append(StringUtils.hasText(group.getTitle()) ? group.getTitle() : "未命名")
                .append('\n');
        if (StringUtils.hasText(group.getGoal())) {
            sb.append("目标：").append(group.getGoal()).append('\n');
        }
        sb.append("当前阶段：")
                .append(TeamMessageService.stageLabel(group.getCurrentStage()))
                .append('\n');

        sb.append("\n========== 可用角色 ==========\n");
        for (Role role : TeamRoles.all()) {
            String enabled = "启用";
            try {
                TeamMember m = groupService.requireMember(group.getId(), role.roleKey());
                enabled = m.available() ? "启用" : "已停用";
            } catch (Exception ignored) {
                enabled = "未创建";
            }
            sb.append("- ")
                    .append(role.roleKey())
                    .append("（")
                    .append(role.displayName())
                    .append("，")
                    .append(enabled)
                    .append("）：")
                    .append(role.duty())
                    .append('\n');
        }

        if (pendingUserInput != null) {
            sb.append("\n========== 用户刚说的话 ==========\n")
                    .append(pendingUserInput)
                    .append('\n');
        }

        sb.append("\n========== 最近的群聊记录 ==========\n");
        int keep = Math.max(5, props.getTeamContextMessages());
        int from = Math.max(0, history.size() - keep);
        if (history.isEmpty()) {
            sb.append("（暂无）\n");
        }
        for (int i = from; i < history.size(); i++) {
            TeamMessage m = history.get(i);
            sb.append('[')
                    .append(speakerLabelOf(m))
                    .append("] ")
                    .append(clip(m.getContent(), 1200))
                    .append('\n');
        }

        if (!recentTasks.isEmpty()) {
            sb.append("\n========== 最近的任务与结论 ==========\n");
            for (TeamTask task : recentTasks) {
                sb.append("- ")
                        .append(task.getRoleKey())
                        .append("（")
                        .append(task.getStatus())
                        .append("）");
                if (StringUtils.hasText(task.getError())) {
                    sb.append(" 失败原因：").append(clip(task.getError(), 300));
                } else if (StringUtils.hasText(task.getSummary())) {
                    sb.append(" 结论摘要：").append(clip(task.getSummary(), RESULT_CONTEXT_CHARS));
                }
                sb.append('\n');
            }
        }

        if (!artifacts.isEmpty()) {
            sb.append("\n========== 已有交付物 ==========\n");
            int limit = Math.min(artifacts.size(), 30);
            for (int i = 0; i < limit; i++) {
                sb.append("- ").append(artifacts.get(i).getName()).append('\n');
            }
        }

        sb.append("\n========== 输出要求 ==========\n");
        sb.append("只输出一个 JSON 对象，不要用 markdown 代码块包裹，不要输出任何额外文字：\n");
        sb.append("{\"thought\":\"你的内部判断\",\"speak\":\"要发到群里给用户看的话，可为空\",")
                .append("\"action\":\"assign|ask_user|finish\",\"role\":\"要派活的角色 roleKey\",")
                .append(
                        "\"instruction\":\"派给该角色的具体任务指令\",\"stage\":\"requirement|design|code|test|deploy|accept|done\"}\n\n");
        sb.append("规则：\n");
        sb.append("1. action=assign 时 role 必须是上面列出的某个 roleKey，instruction 要具体可执行（做什么、边界、按什么格式交）。\n");
        sb.append("2. action=ask_user 用于信息不足或需要用户拍板，此时 speak 必须写清你要问什么。\n");
        sb.append("3. action=finish 用于本轮确实无需再推进（例如用户只是闲聊，或整个项目已交付完成）。\n");
        sb.append("4. 一次只派一个角色；不要给 manager 派活。\n");
        sb.append("5. stage 填该角色所属阶段，用于展示进度。\n");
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
            log.warn("读取项目群 {} 的最近任务失败: {}", groupId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 解析项目经理返回的 JSON 决策。
     *
     * <p>容错三处：模型可能把 JSON 包在 ```json 代码块里；可能在 JSON 前后加解释；
     * 可能漏字段。因此先剥代码块、再截取第一个 { 到最后一个 }、缺字段时按语义兜底。
     */
    Decision parseDecision(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return new Decision(ACTION_ASK_USER, null, null, "我这边没能形成下一步计划，能再补充一点信息吗？", null);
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
            return new Decision(ACTION_ASK_USER, null, null, text, null);
        }
        try {
            JsonNode node = objectMapper.readTree(text.substring(start, end + 1));
            String action = textOf(node, "action").toLowerCase(java.util.Locale.ROOT);
            if (!ACTION_ASSIGN.equals(action) && !ACTION_ASK_USER.equals(action) && !ACTION_FINISH.equals(action)) {
                action = ACTION_ASK_USER;
            }
            String role = textOf(node, "role");
            String instruction = textOf(node, "instruction");
            String speak = textOf(node, "speak");
            String stage = textOf(node, "stage");
            if (ACTION_ASSIGN.equals(action) && !StringUtils.hasText(role)) {
                // 说要派活却没给角色：按「需要用户确认」处理，避免盲目派给某个默认角色
                return new Decision(ACTION_ASK_USER, null, null, speak, stage);
            }
            return new Decision(action, role, instruction, speak, stage);
        } catch (Exception e) {
            log.warn("解析调度决策失败，按需要用户确认处理: {}", e.getMessage());
            return new Decision(ACTION_ASK_USER, null, null, text, null);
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
    private String speakerLabelOf(TeamMessage m) {
        String role = m.getRole() == null ? "" : m.getRole();
        return switch (role) {
            case TeamMessage.ROLE_USER -> "用户";
            case TeamMessage.ROLE_MANAGER -> "项目经理";
            case TeamMessage.ROLE_AGENT -> StringUtils.hasText(m.getSenderName())
                    ? m.getSenderName()
                    : messageService.roleDisplayName(m.getSenderRoleKey());
            default -> "系统";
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
