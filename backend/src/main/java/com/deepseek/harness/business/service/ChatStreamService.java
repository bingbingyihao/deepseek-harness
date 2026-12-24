package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.Permissions;
import com.deepseek.harness.business.config.RemotePolicies;
import com.deepseek.harness.business.config.WorkModes;
import com.deepseek.harness.business.dao.MessageColumnLimits;
import com.deepseek.harness.business.mcp.McpManager;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.tool.CommandMask;
import com.deepseek.harness.business.tool.RecognizeImageTool;
import com.deepseek.harness.business.tool.RemoteRisk;
import com.deepseek.harness.business.tool.RemoteTool;
import com.deepseek.harness.business.tool.Tool;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.deepseek.harness.business.tool.ToolResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.common.Utf8;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 对话流式服务：调用 DeepSeek 真实模型，支持内置工具调用循环。
 *
 * <p>单轮用户消息内最多执行 {@link #maxToolRounds} 次模型调用：模型请求工具 → 执行并回传结果 →
 * 再调用模型，直到模型直接给出正文。SSE 事件：reasoning_start → reasoning_step ×N →
 * tool ×N（running → done）→ message_start → message_delta ×N → stats → done；
 * 用户主动中断时以 stopped 结束。
 *
 * <p>运行管理：
 * <ul>
 *   <li>同一会话同时只允许一个生成任务（{@link #activeRuns}），避免断线重连后并发生成造成落库错乱；
 *   <li>SSE 客户端断开不会终止后台生成（发送失败仅置为静默），生成完成后照常落库，便于前端重连后拉取完整结果；
 *   <li>用户点击「停止」通过 {@link #cancel(Long)} 通知 {@link DeepSeekClient.CancelToken} 打断模型调用，
 *       并把已生成的部分内容落库（partial）。
 * </ul>
 *
 * <p>历史落库：含工具调用的 assistant 轮次与 role=tool 的结果均独立成行，
 * 供下一轮对话重建 OpenAI 消息序列；展示用的最终 assistant 行携带聚合的工具卡片。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatStreamService {

    /**
     * 单轮用户消息内允许的最大模型调用次数（轮次 = 模型请求 → 工具执行 → 再请求 的循环次数）。
     *
     * <p>为什么要有上限：模型可能陷在「调工具 → 结果不满意 → 再调」的循环里出不来。
     * 没有上限时这轮对话会一直跑下去，用户既等不到结果、也不知道它在干什么。
     *
     * <p>取值权衡：太小会误伤正常的长任务（重构一个模块动辄几十次工具调用），
     * 太大则一旦模型跑偏就要等很久才停。默认 5000 是「基本不可能被正常任务碰到、
     * 但又能在模型死循环时兜住」的量级；如需收紧可配置 {@code harness.max-tool-rounds}。
     *
     * <p>用 {@code @Value} 注入而非 static 常量：既便于现场按需调整，也不会改变
     * {@code @RequiredArgsConstructor} 生成的构造签名（单测直接 new 出实例时取默认值）。
     */
    @Value("${harness.max-tool-rounds:5000}")
    private int maxToolRounds = 5000;

    /** 实际生效的轮次上限：配置成 0/负数属于误配，回退到默认 5000 而不是「一轮都不跑」。 */
    private int effectiveMaxToolRounds() {
        return maxToolRounds > 0 ? maxToolRounds : 5000;
    }

    /**
     * 单轮最多处理的远程命令条数（逐条确认 / 只读自动策略下）。
     *
     * <p>不是安全上限（安全靠审批与禁止规则），而是<b>人因保护</b>：一轮里让用户连续点十几次「允许」，
     * 到第 5 次之后基本就是无脑点击了。分轮处理能让每次决策保持注意力。
     */
    private static final int MAX_REMOTE_CALLS_PER_ROUND = 5;

    /**
     * 「统一允许」策略下的单轮远程命令上限（放宽但仍有界）。
     *
     * <p>此时没有人需要点「允许」，上面那条人因保护就失去了意义；但完全不设上限会让
     * 「模型在错误方向上连发几十条命令」无人察觉，故保留一个较高的硬上限作为安全阀。
     */
    private static final int MAX_REMOTE_CALLS_PER_ROUND_AUTO = 30;

    /** Ask 模式下等待用户批准的最长秒数；超时按拒绝处理（保守默认）。 */
    private static final int ASK_TIMEOUT_SECONDS = 300;

    /**
     * 远程操作的审批超时（单独放宽）。
     *
     * <p>远程场景里用户需要读完 AI 解释、判断风险、可能还要确认这个服务是谁在维护，
     * 5 分钟很容易不够用。超时的行为依然是<b>按拒绝处理</b>——绝不因为「等太久了」而放行。
     */
    private static final int REMOTE_ASK_TIMEOUT_SECONDS = 1800;

    /** 全局同时进行的生成任务上限（对应执行线程数）。 */
    private static final int MAX_CONCURRENT_RUNS = 16;

    /**
     * 单次任务追加补充说明的<b>软上限</b>（只用于日志提示，不再拒绝请求）。
     *
     * <p>历史实现是一条硬上限：超过 5 条直接 429。实际使用中 5 条远远不够——
     * 长任务里用户「看到跑偏就补一句」往往十几次，被硬拦住只得中断重发，
     * 既丢掉了已经跑完的探测结果，也要重新组织语言。
     *
     * <p>补充说明本身已经受两道约束：单条正文有字符上限（{@link #MAX_SUPPLEMENT_CHARS}），
     * 且只在轮次边界注入（不会破坏 tool_calls 配对）。因此这里放开条数限制，
     * 只保留一个「追加得比较多了」的日志提示，便于排查上下文膨胀。
     */
    private static final int SUPPLEMENTS_HINT_THRESHOLD = 20;

    /**
     * SSE 心跳间隔（秒）：长时间无业务事件时周期性下发 heartbeat 事件。
     *
     * <p>取值需明显小于常见中间层（网关 / Nginx / 企业代理）的空闲回收阈值（多为 60s），
     * 故取 15s。
     */
    private static final int SSE_HEARTBEAT_SECONDS = 15;

    /** 心跳调度器：所有会话共用（守护线程，应用关闭时随线程池一起收敛）。 */
    private static final java.util.concurrent.ScheduledExecutorService heartbeatScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    /** Run 事件日志环形上限：超过后丢弃最早事件，控制断线重连回放的内存与耗时。 */
    static final int MAX_LOG_EVENTS = 2000;

    /**
     * 运行 id 生成器：每次 {@link Run} 构造时取号。
     *
     * <p>用途见 {@link Run#runId}——续播游标是 {@code (runId, seq)} 二元组，
     * 只有 runId 对得上时 seq 才有比较意义。
     */
    static final java.util.concurrent.atomic.AtomicLong RUN_ID_SEQ = new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * reasoning / tools / tool_calls 等 JSON 字段存库的兜底上限（其中 reasoning 的兜底在
     * {@link #fitDbText} 里按结构精简）。
     *
     * <p>思考内容可能很长，正式列类型应为 MEDIUMTEXT（见 schema.sql 及迁移语句）。
     * 在尚未执行列迁移的环境下，超过 TEXT(64KB) 会导致整条消息插入失败。
     *
     * <p>该值只作为 {@link MessageColumnLimits} 探测不到时的保守参考；
     * 真正生效的上限由列的真实类型决定（见 {@link #fitAndUpdateTools}）。
     */
    private static final int MAX_DB_JSON_BYTES = 60_000;

    /** 单条工具结果回传模型前的字符上限：超长结果截断后再回传，避免把上下文与落库同时撑爆。 */
    private static final int MAX_TOOL_RESULT_CHARS = 60_000;

    private static final String TOOL_RESULT_TRUNC_SUFFIX = "\n…（工具结果过长已截断；如需完整内容请分段读取，例如 read_file 的 offset/limit）";

    /**
     * tool_calls 中单条 arguments 落库/回传前的字节上限。
     *
     * <p>超过此值的参数（典型是 write_file 的整份 content）会被替换为占位 JSON：
     * OpenAI 历史重建只需要 {@code id} + 函数名 + 合法的 arguments 字符串，
     * 而下一个请求里真正有用的工具结果已在 role=tool 消息中完整存在。
     */
    private static final int ARGUMENTS_PERSIST_BYTES = 16_000;

    private final SessionService sessionService;
    /**
     * 读取 Agent 主目录（知识库）以注入提示词。
     *
     * <p>为什么注入文本而不是让工具去读：同一 Agent 可能发布给多个使用者，
     * 若工具根目录设为共享主目录，A 的会话就能读到 B 会话产出的文件。
     * 注入只带「文件清单 + README 正文」，既让模型知道这个 Agent 是什么，
     * 又不破坏会话之间的隔离。
     */
    private final AgentWorkspaceService agentWorkspaceService;

    private final MessageService messageService;
    private final WorkspaceService workspaceService;
    private final ConfigService configService;
    private final ProviderService providerService;
    private final SkillService skillService;
    private final SshAuditService sshAuditService;
    private final MemoryService memoryService;
    private final McpManager mcpManager;
    private final ToolRegistry toolRegistry;
    private final DeepSeekClient deepSeekClient;
    private final ImageRecognitionService imageRecognitionService;
    private final ObjectMapper objectMapper;

    /**
     * 对象存储（用于把图片识别的「附件 key」解析成可访问地址，随工具卡下发）。
     *
     * <p><b>字段注入而非构造参数</b>：理由与 {@link #versionControlService} 一致 ——
     * 本类由 {@code @RequiredArgsConstructor} 生成构造器，多处单测直接
     * {@code new ChatStreamService(...16 个 null)}；加一个构造参数会让它们全部编译失败。
     * 为 null 时退化为「不解析地址」，只下发原始 key（前端仍能按 key 走代理下载）。
     */
    @Autowired(required = false)
    private ObjectStorageService objectStorageService;

    private final MessageColumnLimits columnLimits;
    /** token 消耗记录（后台统计用）；写失败不影响对话，见 TokenUsageService.record。 */
    private final TokenUsageService tokenUsageService;

    /**
     * 对话级本地版本管理（旁路能力，可为 null）。
     * /**
     * 对话级本地版本管理（旁路能力，可为 null）。
     *
     * <p><b>刻意用字段注入而不是构造注入</b>：本类由 {@code @RequiredArgsConstructor} 生成构造器，
     * 且既有单测（如 {@code ChatStreamServiceMaxRoundsTest}）直接 {@code new} 出实例并传固定个数的 null。
     * 加一个构造参数会让这些测试全部编译失败，而版本管理本来就是「有没有都能跑」的旁路能力，
     * 因此用 {@code @Autowired(required = false)} 保住构造签名不变（为 null 时所有钩子直接跳过）。
     */
    @Autowired(required = false)
    private VersionControlService versionControlService;

    /**
     * Agent 访问控制（用于把 Agent 的能力上限与使用者权限取更严）。
     *
     * <p><b>同样刻意用字段注入</b>，理由与 {@link #versionControlService} 一致：
     * 保住 {@code @RequiredArgsConstructor} 的构造签名，避免既有单测全部编译失败。
     *
     * <p>为 null 时的行为：本类只在「会话属于某个 Agent」时才会用到它，
     * 而 Agent 会话必然经由 {@code AgentChatService} 创建、那里一定注入了本服务的实现，
     * 因此 null 只可能出现在「单测直接 new 出来的实例 + 普通会话」这条路——那条路上用不到它。
     * 为保险起见，{@link #effectivePermission(Long, Long, Agent)} 里做了 null 兜底（按 Agent 上限最严处理）。
     */
    @Autowired(required = false)
    private AgentAccessService agentAccessService;

    /**
     * 工作目录路径解析器。<b>字段注入而非构造参数</b>：
     *
     * <p>本类的构造器签名被多处单测直接 new 使用（见 ChatStreamServiceToolPermissionTest 等），
     * 加一个构造参数会让它们全部编译失败——而那些测试关心的是权限门控与轮次上限，
     * 与路径解析毫无关系。这里沿用本类已有的 {@code versionControlService} 做法：
     * 允许为空，为空时直接退化为「没有工作区」，把这些附加能力与主流程解耦。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkspacePathResolver workspacePathResolver;

    /** 会话 → 当前活跃运行。保证同一会话并发安全（并发请求直接拒绝）。 */
    private final Map<Long, Run> activeRuns = new ConcurrentHashMap<>();

    /**
     * 生成任务执行线程池：线程数与全局并发上限一致，任务都在 handle() 中兜底释放。
     *
     * <p>用「命名线程 + 关闭钩子」而非无参 newFixedThreadPool：默认线程是守护线程之外的
     * non-daemon，不收敛会让 JVM 退出时残留；线程名便于排查线程泄漏（见 {@link #shutdown}）。
     */
    private final ExecutorService executor = Executors.newFixedThreadPool(MAX_CONCURRENT_RUNS, runThreadFactory());

    private static ThreadFactory runThreadFactory() {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, "chat-stream-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    /** 全局并发许可：超过上限的新生成任务直接返回 429（避免无限堆线程）。 */
    private final Semaphore runSlots = new Semaphore(MAX_CONCURRENT_RUNS);

    /** 应用关闭时收敛线程池与在途运行，避免 JVM 退出时残留非守护线程与孤儿子进程。 */
    @PreDestroy
    public void shutdown() {
        activeRuns.values().forEach(run -> {
            try {
                run.token.cancel();
            } catch (RuntimeException e) {
                log.warn("关闭时取消会话 {} 的运行失败: {}", run.sessionId, e.getMessage());
            }
        });
        executor.shutdownNow();
        log.info("对话流式线程池已关闭");
    }

    /** 单轮工具调用的结果。 */
    private record ToolRound(
            String content,
            List<DeepSeekClient.ToolCallRef> calls,
            List<Map<String, Object>> callDefs,
            Map<String, Object> usage) {}
    /** 无头运行的事件（与 SSE 事件同名同结构，供团队协作转成群消息播报）。 */
    public record HeadlessEvent(String name, Object data) {}

    /** 开局准备的产物（见 {@link #prepare}）：模型端点 + 初始消息序列 + 工具定义 + 工具上下文。 */
    private record Prepared(
            DeepSeekClient.Endpoint endpoint,
            String resolvedModel,
            ToolContext toolContext,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> toolDefs) {}

    private static final class PendingAsk {
        final Long id;
        /** 审批结果：三态动作 + 手动执行回填输出；由 run 线程 await，外部线程 decide 完成。 */
        final CompletableFuture<Decision> decided = new CompletableFuture<>();

        PendingAsk(Long id) {
            this.id = id;
        }
    }

    /** 审批三态：allow=agent 执行 / manual=用户自行执行 / deny=拒绝。 */
    enum AskAction {
        ALLOW,
        MANUAL,
        DENY;

        /** 解析前端传入的动作；未知/为空时按旧协议的 approved 推导（fail-closed 到 deny）。 */
        static AskAction parse(String action, boolean approved) {
            if (action != null) {
                String value = action.trim().toLowerCase();
                if ("allow".equals(value)) {
                    return ALLOW;
                }
                if ("manual".equals(value)) {
                    return MANUAL;
                }
                if ("deny".equals(value)) {
                    return DENY;
                }
            }
            return approved ? ALLOW : DENY;
        }
    }

    /** 用户对一次工具调用的决定。 */
    private record Decision(AskAction action, String manualOutput) {

        static Decision allow() {
            return new Decision(AskAction.ALLOW, null);
        }

        static Decision deny(String reason) {
            return new Decision(AskAction.DENY, reason);
        }
    }

    /** 待用户手动执行的命令（挂起清单项）。 */
    private record PendingManual(String toolCallId, String toolName, String target, String command, long askId) {}

    /**
     * Ask 等待结果：allowed=false 时 reason 为展示给模型/用户的拒绝原因。
     *
     * <p>{@code askId} 只在真正走过审批的情况下有值。它必须一路传到工具卡事件里：
     * 用户选「我来执行」后要凭这个 id 回填终端输出，缺了它前端就找不到对应记录。
     */
    private record Approval(boolean allowed, String reason, Decision decision, Long askId) {

        static Approval allow() {
            return new Approval(true, null, Decision.allow(), null);
        }

        static Approval manual(Decision decision, Long askId) {
            return new Approval(true, null, decision, askId);
        }

        static Approval deny(String reason) {
            return new Approval(false, reason, Decision.deny(reason), null);
        }
    }

    /**
     * 一次对话运行上下文：会话维度广播 + 取消令牌。
     *
     * <p>支持多个 SSE 客户端（原始发送方 + 断线重连后的续播方）：
     * 每个事件先追加到 {@code log}（供新客户端回放），再广播给当前存活客户端；
     * 某一客户端断连不影响其余客户端与后台生成。
     *
     * <p>包内可见（而非 private）以便同包单测直接驱动权限门控（见 ChatStreamServiceToolPermissionTest）。
     */
    static final class Run {
        /**
         * 一条已下发（或待回放）的业务事件。
         *
         * <p>{@code seq} 是本轮内单调递增的序号（从 1 开始）：它同时是 SSE 帧的 {@code id:} 字段
         * 和前端续播时携带的游标。没有它就只能「从头整轮回放」，于是重连后前端会看到
         * 「增量之后又整轮重放一遍」的重叠（本类曾经正是如此，见 {@link #attach}）。
         */
        private record SseEvent(long seq, String name, Object data) {}

        private static final class Client {
            final SseEmitter emitter;

            Client(SseEmitter emitter) {
                this.emitter = emitter;
            }
        }

        final Long sessionId;

        /**
         * 本次运行的唯一标识（进程内单调递增）。
         *
         * <p><b>为什么需要它</b>：{@code seq} 只在单个 Run 内有意义，换一轮就会从 1 重新开始。
         * 若游标只带 {@code seq}，客户端拿「上一轮的第 120 号」来续播新一轮时，
         * 后端会把「新一轮 1..120 号」当成已收到而跳过——内容静默丢失。
         * 因此续播游标由 {@code (runId, seq)} 二元组构成：runId 不一致即视为新客户端，
         * 从头回放本轮的可用事件，再由 {@code replay_gap}/{@code log_truncated} 引导对齐。
         */
        final long runId = ChatStreamService.RUN_ID_SEQ.incrementAndGet();

        final DeepSeekClient.CancelToken token = new DeepSeekClient.CancelToken();
        volatile String effectivePermission;
        /**
         * 无头运行的收尾通知（团队协作等没有 SSE 客户端的调用方据此阻塞等待）。
         *
         * <p>为空表示这是普通 SSE 运行；非空时 {@link #handle} 收尾后会 complete 它。
         */
        volatile java.util.concurrent.CompletableFuture<Void> headlessFinished;

        /** 无头运行的事件监听（把过程信息转给团队侧在群里播报）；普通 SSE 运行为 null。 */
        volatile java.util.function.Consumer<HeadlessEvent> listener;

        /** 本轮最终正文（无头运行的返回值来源；普通运行不使用）。 */
        volatile String finalContent;

        /** 本轮失败原因（无头运行的返回值来源）；为 null 表示正常完成。 */
        volatile String failureMessage;

        /** 本轮是否被用户/调度方中断。 */
        volatile boolean cancelledByUser;

        /**
         * 本次运行生效的服务器命令审批策略（见 {@link RemotePolicies}）。
         *
         * <p>与 {@link #effectivePermission} 一样在开局即固定：否则用户在生成过程中改了策略，
         * 同一个任务里前一条命令走「逐条确认」、后一条走「统一允许」，事后复盘会看不懂。
         */
        volatile String remotePolicy = RemotePolicies.ASK_EACH;

        /**
         * 本轮发起人（仅用于 token 消耗记录）。
         *
         * <p>刻意不参与任何权限判定：用户端当前不区分使用人，会话由所有登录用户共享。
         * 这两个字段只让后台能回答「这些 token 是谁花的」，不改变任何访问行为。
         */
        volatile Long userId;

        /** 发起人登录名快照（与 userId 配套）。 */
        volatile String username;
        /**
         * 本次运行强制使用的模型名（可空 = 用解析出来的活跃提供商模型）。
         *
         * <p>目前有两个来源：项目群里「按活儿的轻重给不同成员配不同模型」
         * （{@code team_member.model}），以及 Agent 对话页本次选中的模型。
         * 它必须在这里生效——否则界面上选完、库里也存了，实际跑起来还是全用默认，
         * 属于「配置看起来生效了但完全没用」的那类问题。
         *
         * <p>只覆盖 model 字段，baseUrl / apiKey 仍取自归属人自己的提供商：
         * 模型名是同一个渠道内的选择，换渠道应该去换提供商而不是在这里填。
         */
        volatile String modelOverride;

        /**
         * 本轮所属的 Agent（{@code null} = 管理模式的普通会话）。
         *
         * <p><b>为什么放在 Run 上而不是每次去查会话</b>：{@link #prepare} 里要用它六次
         * （技能过滤、权限取 min、工具白名单、提示注入、模型默认值、只读判定），
         * 每次都 {@code selectById} 就是六次重复查询，且在生成过程中配置被改会前后不一致。
         * 与 {@link #effectivePermission} 一样，<b>开局固定</b>。
         *
         * <p>取值来源：{@code stream()} 里由调用方（AgentChatController）传入；
         * 普通会话的入口不设它，保持 null 即「无 Agent」语义。
         */
        volatile Agent agent;

        /**
         * 本次运行生效的技能清单（{@code null} = 不启用 Agent 语义，按老逻辑注入用户自己的技能）。
         *
         * <p><b>为什么要单独一个字段表示「已经解析过」</b>：Agent 模式下「没有技能」
         * 是一个合法且常见的状态（{@code allowed_skills} 为空），而 {@code null} 又要表达
         * 「走老逻辑」。用一个显式字段区分，避免「空列表」被误当成「没设过」而回落到全量技能。
         */
        volatile java.util.List<Skill> agentSkills;

        /**
         * Agent 模式下允许的工具名白名单（{@code null} = 不限制；空集合 = 一个都不给）。
         *
         * <p>与 {@link #agentSkills} 同理：{@code null} 与空集合语义不同，必须能区分。
         */
        volatile java.util.Set<String> agentToolWhitelist;

        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final List<Client> clients = new ArrayList<>();
        private final List<SseEvent> log = new ArrayList<>();

        /**
         * 本轮事件序号：{@link #recordAndSend} 每下发一条业务事件自增一次（心跳不占号）。
         *
         * <p>只在 {@link #recordAndSend}（synchronized）与 {@link #attach}（synchronized）
         * 内读写，与 {@code log} 共用同一把锁，因此不需要额外同步。
         */
        private long seq;

        /**
         * 已「落库到」的事件序号：该序号及之前的事件，其内容都已经写进 {@code chat_message}。
         *
         * <p><b>为什么需要它</b>：前端切回会话时会先 {@code loadMessages} 拉一遍库内消息，
         * 此时它手上<b>已经有</b>落库部分的内容。若续播仍从头回放整轮事件，
         * 同一段思考/工具卡就会出现两遍——这正是用户反馈的「增量之后又整轮重放」。
         * 带着这个水位续播，就只补「尚未落库」的那一段。
         *
         * <p>更新点是每一次消息落库（过程行、工具结果、最终正文、补充说明）：
         * 那些调用都发生在对应事件发出之后，所以「当前 seq 都已落库」是成立的。
         */
        private long persistedThroughSeq;

        /**
         * 标记「截至当前序号的事件都已落库」。
         *
         * <p>故意取「当前序号」而不是精确的逐事件水位：事件与落库是一对多关系
         * （一条过程行承载一轮的思考与工具卡），精确水位既难维护也容易算漏。
         * 略微保守地少回放一点，比回放多了在界面上重复更可取——重复的内容库里都有，
         * 而缺的那一点会在本轮收尾的 {@code syncMessagesToServer} 里补齐。
         */
        synchronized void markPersisted() {
            persistedThroughSeq = seq;
        }

        /**
         * 本轮事件日志是否已被环形上限截断过（只用于「截断通知」去重）。
         *
         * <p>超限之后每来一条事件都会触发裁剪，若每条都通知前端，等于把用户刷屏一遍；
         * 而前端只要收到一次就会整体重拉消息列表，第二次通知没有增量价值。
         */
        private boolean logTruncated;

        /** Ask 审批：askId → 挂起的批准请求；由 run 线程 await，外部线程 decide 完成。 */
        final Map<Long, PendingAsk> pendingAsks = new ConcurrentHashMap<>();

        final AtomicLong askSeq = new AtomicLong(1);
        /** 用户选择「本次任务都允许」后置位，后续写类工具不再逐次询问。 */
        final AtomicBoolean trustWrite = new AtomicBoolean(false);

        /**
         * 本会话待用户手动执行的命令清单（选择「我来执行」后登记，供前端提醒用户别忘了跑）。
         *
         * <p>为什么需要它：用户点了「我来执行」后可能切走、忘了跑，而 agent 已经在用只读命令验证状态，
         * 于是双方对「命令到底跑没跑」产生错位。有一个可见清单，用户自己也能核对还有哪些没落地。
         */
        final Map<Long, PendingManual> pendingManual = new ConcurrentHashMap<>();

        /** 单轮已执行的远程命令次数（用于限制单轮数量，缓解审批疲劳）。 */
        final AtomicLong remoteCallsInRound = new AtomicLong(0);

        /**
         * 用户在任务执行过程中追加的补充说明（待注入模型上下文）。
         *
         * <p>为什么用队列而不是直接改 messages：模型一旦开始流式输出，本次请求的输入就已经固定了，
         * 中途改 messages 对正在进行的这次调用毫无作用。补充内容只能在<b>轮次边界</b>（两次模型调用之间）
         * 注入，才不会破坏 tool_calls 与 tool 结果的配对关系。
         */
        final java.util.concurrent.ConcurrentLinkedQueue<String> pendingSupplements =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        /** 已接受的补充说明条数（用于限制单次任务的补充次数，避免无限追加）。 */
        final AtomicLong supplementCount = new AtomicLong(0);

        /**
         * 本轮最终回复落库后的消息 id（收尾落库时写入，失败或极早中断保持 null）。
         *
         * <p>用途：轮次结束提交版本快照时，把它写进提交尾注，
         * 前端就能把「本轮改动了 N 个文件」精确挂到产生改动的那条回复气泡下。
         */
        volatile Long lastMessageId;

        private final AtomicLong liveChars = new AtomicLong();

        /**
         * 累加当前轮已产出但尚未落库的<b>正文</b>字符数（run 线程写，其它线程读）。
         *
         * <p>只累加正文、不累加思考：思考过程不会发给模型，计入会让占用条虚涨
         * （口径见 {@code MessageService#getContext}）。
         */
        void addLiveChars(long chars) {
            if (chars > 0) {
                liveChars.addAndGet(chars);
            }
        }

        /** 本轮内容已落库：清零实时增量，避免与库内统计重复。 */
        void resetLiveChars() {
            liveChars.set(0);
        }

        long liveChars() {
            return liveChars.get();
        }

        Run(Long sessionId) {
            this.sessionId = sessionId;
        }

        /** 心跳任务：长时间无业务事件时（如工具执行数分钟）仍让中间层看到连接存活。 */
        private java.util.concurrent.ScheduledFuture<?> heartbeatTask;

        /**
         * 启动心跳：按 {@link ChatStreamService#SSE_HEARTBEAT_SECONDS} 周期下发 heartbeat 事件。
         *
         * <p>必要性：工具执行、模型长时间思考期间 SSE 上没有任何字节流动，中间的网关/代理会按
         * 「空闲」回收连接，前端于是在无任何事件的情况下静默停住（且后端任务仍在跑，
         * 再发消息还会撞上 409）。心跳让连接始终处于活动状态。
         */
        synchronized void startHeartbeat() {
            if (heartbeatTask != null) {
                return;
            }
            heartbeatTask = ChatStreamService.heartbeatScheduler.scheduleWithFixedDelay(
                    () -> {
                        try {
                            if (!heartbeat()) {
                                stopHeartbeat();
                            }
                        } catch (RuntimeException e) {
                            ChatStreamService.log.debug("会话 {} 的心跳发送失败: {}", sessionId, e.getMessage());
                        }
                    },
                    ChatStreamService.SSE_HEARTBEAT_SECONDS,
                    ChatStreamService.SSE_HEARTBEAT_SECONDS,
                    TimeUnit.SECONDS);
        }

        /** 停止心跳（幂等）：运行结束或客户端全部断开时调用，避免定时任务空转。 */
        synchronized void stopHeartbeat() {
            if (heartbeatTask != null) {
                heartbeatTask.cancel(false);
                heartbeatTask = null;
            }
        }
        /** 用户中断时把尚未决定的批准请求全部按拒绝完成，让 run 线程尽快醒来收尾。 */
        synchronized void denyAllPendingAsks() {
            pendingAsks.values().forEach(a -> a.decided.complete(Decision.deny("用户中断了本次生成，该命令未执行。")));
            pendingAsks.clear();
        }

        /**
         * 附加新客户端：按游标回放缺失的事件，随后的广播自动推送给该客户端。
         *
         * <p><b>为什么要游标</b>：这里的原实现是无条件 {@code for (SseEvent ev : log)} 全量重放。
         * 而前端往往在 {@code loadMessages} 之后才接入续播、此时界面上已经有从 {@code chat_message}
         * 拉下来的本轮过程行，于是「整轮回放」与「已落库内容」两份并存，
         * 观感就是「输出增量之后又把全量会话记录输出了一遍」。
         * 带上游标之后，客户端只需要补齐自己没收到的那一段。
         *
         * <p>五种入参语义：
         * <ul>
         *   <li>{@code runId} 与本轮一致且 {@code afterSeq > 0}：只回放 {@code seq > afterSeq} 的事件；</li>
         *   <li>同上但 {@code afterSeq} 早于日志起点（已被环形上限裁掉）：先下发 {@code replay_gap}
         *       说明缺口，再回放现有全部事件——前端据此与库对齐，而不是自己猜「少了哪一段」；</li>
         *   <li>无游标 + {@code hasPersistedContent=false}（发送方首次接入）：回放全部可用事件
         *       ——它手上什么都没有，必须从头发一遍；</li>
         *   <li>无游标 + {@code hasPersistedContent=true}（切走后又切回来）：<b>从已落库水位开始</b>。
         *       此时前端刚 {@code loadMessages} 拿到了库里的本轮过程行，若再从头发一遍就是重复；</li>
         *   <li>{@code runId} 与本轮不一致（带的是上一轮游标）：seq 不可比，按无游标处理。</li>
         * </ul>
         *
         * @param emitter 客户端连接
         * @param cursorRunId 游标所属的运行 id（0 表示没有游标）
         * @param afterSeq 该运行内客户端已收到的最大事件序号（0 表示没有）
         * @param hasPersistedContent 客户端是否已通过拉取消息列表拿到了本轮已落库的内容
         */
        synchronized void attach(SseEmitter emitter, long cursorRunId, long afterSeq, boolean hasPersistedContent) {
            if (completed.get()) {
                completeQuiet(emitter);
                return;
            }
            Client client = new Client(emitter);
            // 只有 runId 对得上，seq 才有可比性；跨轮带过来的序号必须当作「没有游标」
            boolean cursorMatches = cursorRunId == runId && afterSeq > 0;
            long from;
            if (cursorMatches) {
                from = afterSeq;
            } else if (hasPersistedContent) {
                // 前端手里已有库内内容：从「已落库水位」接着播，避免与库内过程行重复。
                // 它是本端的保守下界——宁可少回放一点（收尾有全量同步补齐），也不要在界面上叠两份。
                from = persistedThroughSeq;
            } else {
                from = 0L;
            }
            if (cursorMatches) {
                long oldest = log.isEmpty() ? seq + 1 : log.get(0).seq();
                if (from < oldest - 1) {
                    // 缺口：客户端手上的游标早于日志起点，中间那一段已经不在内存里了。
                    // 先告诉它缺了多少（前端据此重拉消息列表对齐），回放仍从现有起点开始，不丢后续增量。
                    Map<String, Object> gap = new LinkedHashMap<>();
                    gap.put("from", from);
                    gap.put("oldest", oldest);
                    gap.put("dropped", oldest - from - 1);
                    gap.put("reason", "断线期间的事件已超出回放缓冲，缺口部分请以会话记录为准");
                    if (!sendTo(client, 0L, "replay_gap", gap)) {
                        completeQuiet(emitter);
                        return;
                    }
                    from = oldest - 1;
                }
            }
            clients.add(client);
            for (SseEvent ev : log) {
                if (ev.seq() <= from) {
                    continue;
                }
                if (!sendTo(client, ev.seq(), ev.name(), ev.data())) {
                    clients.remove(client);
                    completeQuiet(emitter);
                    logClientDisconnected(1);
                    return;
                }
            }
        }

        /** 附加新客户端（不带任何上下文信息）：按「新客户端」处理，回放全部可用事件。 */
        synchronized void attach(SseEmitter emitter) {
            attach(emitter, 0L, 0L, false);
        }

        /** 记录事件并广播给所有存活客户端（同一会话仅一个执行线程写入）。 */
        synchronized void recordAndSend(String name, Object data) {
            long seq = ++this.seq;
            log.add(new SseEvent(seq, name, data));
            // 环形上限：超长回合只保留最近的事件，避免内存与断线重连回放成本无界增长。
            //
            // 截断必须让前端知道：回放只覆盖尾部，若某个回合的事件数超过上限（长回合、
            // 大批工具调用时很常见），刷新/重连后拼出来的内容就会比实际发生的少一截——
            // 观感是「刷新前看到的一大段思考与工具卡，刷新后不见了」。
            // 广播 log_truncated 让前端收到就整体重拉一次消息列表，以服务端为准对齐
            // （进程内的事件日志只是「续播用的临时缓冲」，持久化的真相始终在 chat_message）。
            if (log.size() > ChatStreamService.MAX_LOG_EVENTS) {
                int dropped = log.size() - ChatStreamService.MAX_LOG_EVENTS;
                log.subList(0, dropped).clear();
                if (!logTruncated) {
                    logTruncated = true;
                    // keptFrom 一并下发：前端知道「从哪个序号开始还能续播」，
                    // 配合 replay_gap 就能把「缺的是哪一段」讲清楚，而不是只能整轮重拉
                    broadcast(
                            "log_truncated",
                            Map.of(
                                    "dropped",
                                    dropped,
                                    "kept",
                                    ChatStreamService.MAX_LOG_EVENTS,
                                    "keptFrom",
                                    log.isEmpty() ? seq + 1 : log.get(0).seq(),
                                    "reason",
                                    "本次回合的事件过多，较早的过程已不再用于断线回放"));
                }
            }
            broadcast(seq, name, data);
        }

        /**
         * 心跳：只广播给当前存活的客户端，不写入事件日志。
         *
         * <p>不写日志的原因：断线重连时会回放整个日志，心跳帧既会挤占回放体积、也会无谓地刷屏；
         * 心跳的唯一作用是让中间层看到连接仍在活动，重放历史心跳没有意义。
         *
         * @return 是否还有存活客户端（false 表示已全部断开，可由调用方停止心跳）
         */
        synchronized boolean heartbeat() {
            if (completed.get() || clients.isEmpty()) {
                return false;
            }
            return broadcast("heartbeat", Map.of("ts", System.currentTimeMillis()));
        }

        /** 把一条业务事件（带序号）广播给所有存活客户端，并剔除发送失败的连接。 */
        private boolean broadcast(long seq, String name, Object data) {
            return broadcastToAll(c -> sendTo(c, seq, name, data));
        }

        /**
         * 把一条不占序号的事件（心跳、截断通知等控制帧）广播给所有存活客户端。
         *
         * <p>控制帧不进事件日志、也不占用 {@link #seq}：它们不参与「从哪一条继续」的语义，
         * 一旦占号，客户端的游标推进就会与实际可回放范围错位。
         */
        private boolean broadcast(String name, Object data) {
            return broadcastToAll(c -> sendTo(c, 0L, name, data));
        }

        /** 广播的公共部分：逐个发送、剔除失败连接，并返回是否还有存活客户端。 */
        private boolean broadcastToAll(java.util.function.Predicate<Client> sender) {
            int dropped = 0;
            List<Client> alive = new ArrayList<>(clients.size());
            for (Client c : clients) {
                if (sender.test(c)) {
                    alive.add(c);
                } else {
                    dropped++;
                }
            }
            clients.clear();
            clients.addAll(alive);
            if (dropped > 0) {
                logClientDisconnected(dropped);
            }
            return !alive.isEmpty();
        }

        /** 客户端断连属正常现象，仅记一行便于排查，不中断后台生成。 */
        private void logClientDisconnected(int count) {
            ChatStreamService.log.info("会话 {} 的 SSE 客户端连接断开（页面关闭/刷新等），已移除该客户端，生成任务继续执行（数量 {}）", sessionId, count);
        }

        /** 结束所有客户端连接（幂等）。 */
        synchronized void completeAll() {
            completed.set(true);
            for (Client c : clients) {
                completeQuiet(c.emitter);
            }
            clients.clear();
        }

        /**
         * 向单个客户端发送一帧。
         *
         * <p>{@code seq > 0} 时把这帧的游标写成 SSE 的 {@code id:} 字段，格式为
         * {@code <runId>-<seq>}：浏览器端 {@code readEventStream} 会把它记为游标，
         * 重连时带回来，从而只补缺口而不重复回放。带上 runId 是必要的——
         * 单看 seq 无法区分「本轮第 120 条」和「上一轮第 120 条」，跨轮续播会把内容误判为已收到。
         *
         * <p>控制帧（心跳 / 截断通知 / 缺口通知）不写 id，避免客户端把游标推进到
         * 一个实际不可回放的位置。
         */
        private boolean sendTo(Client c, long seq, String name, Object data) {
            try {
                SseEmitter.SseEventBuilder builder =
                        SseEmitter.event().name(name).data(data);
                if (seq > 0) {
                    builder.id(runId + "-" + seq);
                }
                c.emitter.send(builder);
                return true;
            } catch (Exception e) {
                // 客户端连接已断开：移除该客户端，后台生成不受影响
                return false;
            }
        }

        private static void completeQuiet(SseEmitter emitter) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 已完成/已断开的 emitter 无需处理
            }
        }
    }

    /**
     * 无头运行的结束结论（供团队协作等「没有前端 SSE 客户端」的调用方使用）。
     *
     * @param content 本轮最终正文（已落库的那条 assistant 消息的正文）
     * @param cancelled 是否被取消（超时或主动停止）
     * @param error 失败原因；为 null 表示正常完成
     * @param messageId 最终 assistant 消息 id（可用于追溯）
     */
    public record HeadlessResult(String content, boolean cancelled, String error, Long messageId) {

        public boolean ok() {
            return error == null && !cancelled;
        }
    }

    /**
     * 无头运行：执行一次完整的「模型 → 工具 → 模型」回合，但不依赖任何 SSE 客户端。
     *
     * <p><b>为什么复用本类而不是另写一套执行器</b>：工具调用循环里塞满了踩过坑才有的细节
     * （工具轮次上限、权限复检、结果截断、上下文瘦身、落库重试、版本快照、中断收尾…），
     * 团队协作的 agent 需要的正是这一整套能力。旁路复制一份必然逐渐走偏。
     *
     * <p>与 {@link #stream} 的差异只有三点：
     * <ul>
     *   <li>不向浏览器广播 SSE，而是把事件转发给 {@code listener}（团队据此在群里播报「谁在干什么」）；
     *   <li>同步阻塞直到本轮结束（带超时），便于调度器串行推进；
     *   <li>结束后把最终正文一并返回，省得调用方再查库。
     * </ul>
     *
     * <p>超时按「取消」处理：调 {@link #cancel(Long)} 打断模型调用与在途工具，
     * 让本轮尽快收尾落库，而不是让调度线程一直挂着。
     *
     * @param sessionId 该 agent 的隐藏会话 id
     * @param content 本次派活拼好的完整输入
     * @param listener 事件监听（可为 null）；事件名与 SSE 事件同名，如 message_delta / tool / notice
     * @param timeoutMs 最长等待毫秒数；&lt;=0 表示不设超时
     */
    public HeadlessResult runHeadless(
            Long sessionId, String content, Consumer<HeadlessEvent> listener, long timeoutMs) {
        return runHeadless(sessionId, content, listener, timeoutMs, null);
    }

    /**
     * 无头运行（可指定模型覆盖）。
     *
     * @param modelOverride 强制使用的模型名；null/空白表示用归属人活跃提供商的模型
     */
    public HeadlessResult runHeadless(
            Long sessionId, String content, Consumer<HeadlessEvent> listener, long timeoutMs, String modelOverride) {
        var headlessSession = sessionService.require(sessionId);
        Run run = new Run(sessionId);
        // 把会话归属人挂到 Run 上：handle() 在另一个线程执行，拿不到任何请求上下文，
        // 而模型端点必须按「谁的数据」解析。
        //
        // 不设这一步的后果是 run.userId 为 null → resolveEndpoint(null)
        // → 回退到部署级 yml 配置（默认 DeepSeek），于是用户在「设置-模型」里
        // 选中的模型对项目群完全不生效：单会话用的是 v4.1-flash，群里却一直是 DeepSeek。
        // 这是「两个模型我选了 A，群会话却用 B」的直接原因。
        run.userId = headlessSession == null ? null : headlessSession.getUserId();
        // 群成员面板可以按成员指定模型，存在 team_member.model 里，这里带上它
        run.modelOverride = modelOverride;
        if (activeRuns.putIfAbsent(sessionId, run) != null) {
            throw new BizException(409, "该角色上一轮任务尚未结束，请等待完成后再派活");
        }
        if (!runSlots.tryAcquire()) {
            activeRuns.remove(sessionId);
            throw new BizException(429, "同时进行的生成任务过多，请稍后重试");
        }
        run.listener = listener;
        try {
            messageService.save(sessionId, "user", content, null, null, null, null, null, null, null);
            sessionService.onMessage(sessionId, content);
        } catch (Exception e) {
            runSlots.release();
            activeRuns.remove(sessionId);
            throw e;
        }
        CompletableFuture<Void> finished = new CompletableFuture<>();
        run.headlessFinished = finished;
        try {
            executor.execute(() -> {
                try {
                    handle(run);
                } finally {
                    finished.complete(null);
                }
            });
        } catch (RuntimeException e) {
            log.error("会话 {} 的无头任务提交失败: {}", sessionId, e.getMessage(), e);
            activeRuns.remove(sessionId);
            runSlots.release();
            throw new BizException(503, "服务正在关闭或繁忙，请稍后重试");
        }
        return awaitHeadless(sessionId, run, finished, timeoutMs);
    }

    /** 等待无头运行收尾（带超时），并汇总为 {@link HeadlessResult}。 */
    private HeadlessResult awaitHeadless(Long sessionId, Run run, CompletableFuture<Void> finished, long timeoutMs) {
        boolean timedOut = false;
        try {
            if (timeoutMs > 0) {
                finished.get(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                finished.get();
            }
        } catch (TimeoutException e) {
            timedOut = true;
            log.warn("会话 {} 的无头任务超过 {}ms 仍未结束，已请求中断", sessionId, timeoutMs);
            cancel(sessionId);
            try {
                // 给收尾留一点时间把已产出内容落库；再等不到就按超时失败返回，绝不无限期挂住调度线程
                finished.get(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 依旧没结束：直接按超时返回
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel(sessionId);
            return new HeadlessResult(null, true, "任务被中断", run.lastMessageId);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String reason = cause.getMessage() == null ? cause.toString() : cause.getMessage();
            return new HeadlessResult(null, false, reason, run.lastMessageId);
        }
        if (timedOut) {
            return new HeadlessResult(null, true, "执行超时（超过 " + (timeoutMs / 1000) + " 秒），已中断", run.lastMessageId);
        }
        String failure = run.failureMessage;
        String text = run.finalContent;
        if (text == null || text.isBlank()) {
            text = latestAssistantContent(sessionId);
        }
        return new HeadlessResult(text, run.cancelledByUser, failure, run.lastMessageId);
    }

    /** 兜底：无头运行结束时若没能拿到正文，就从库里取最后一条 assistant 消息。 */
    private String latestAssistantContent(Long sessionId) {
        try {
            return messageService.latestAssistantContent(sessionId);
        } catch (Exception e) {
            log.warn("读取会话 {} 的最后一条 assistant 消息失败: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /**
     * 无结果块投递到群聊：转发事件而不是让团队侧自己再挂一遍监听。
     *
     * <p>所有业务事件都经 {@link #send} 单点发出，因此只要在这里转一次，
     * 「模型在思考 / 调了什么工具 / 有什么提示」这些过程信息就都能落到群消息里。
     */
    private void forwardToListener(Run run, String name, Object data) {
        Consumer<HeadlessEvent> listener = run.listener;
        if (listener == null) {
            return;
        }
        try {
            listener.accept(new HeadlessEvent(name, data));
        } catch (RuntimeException e) {
            // 监听器异常绝不能影响生成本身（它只负责转发展示信息）
            log.debug("会话 {} 的无头事件监听器抛错，已忽略: {}", run.sessionId, e.getMessage());
        }
    }

    public SseEmitter stream(Long sessionId, String content) {
        return stream(sessionId, content, null, null);
    }

    /**
     * 发送消息并开启流式生成（带发起人信息）。
     *
     * <p>发起人只用于<b>记录</b>（token_usage），不参与任何权限判定：
     * 当前版本用户端不区分使用人，所有登录用户共享同一份会话列表。
     *
     * @param userId 发起人 id（可为 null：团队协作等无头运行场景没有登录用户）
     * @param username 发起人登录名快照（用于统计的可读追溯）
     */
    public SseEmitter stream(Long sessionId, String content, Long userId, String username) {
        return stream(sessionId, content, userId, username, null, null, null);
    }

    /**
     * Agent 对话页的流式生成入口。
     *
     * <p>与上面那个重载的<b>唯一区别</b>是额外带了三样东西，其余流程（落库、命名、并发占位、
     * 心跳、SSE 接管）全部复用同一段代码——这也是为什么 Agent 页能直接享受续播、
     * 上下文压缩、版本快照等既有能力，而不需要另写一套。
     *
     * @param agent 已经由 {@code AgentAccessService#requireUsable} 校验过的 Agent
     * @param agentSkills 已复核归属的技能清单（可为空列表 = 不注入任何技能）
     * @param modelOverride 本次对话页选中的模型（可为 null = 用 Agent 默认或使用者当前提供商）
     */
    public SseEmitter streamForAgent(
            Long sessionId,
            String content,
            Long userId,
            String username,
            Agent agent,
            List<Skill> agentSkills,
            String modelOverride) {
        return stream(sessionId, content, userId, username, agent, agentSkills, modelOverride);
    }

    /**
     * 流式生成的实际实现（含 Agent 参数）。
     *
     * <p>Agent 三个参数<b>同时为 null</b> 时，行为与改造前逐字一致（管理模式完全不受影响）。
     *
     * @param agent 为 null 表示普通会话
     * @param agentSkills 仅当 agent 非 null 时有意义；null 视为「没有技能」
     * @param modelOverride 强制模型名（Agent 页本次选择 / 群成员配置）
     */
    private SseEmitter stream(
            Long sessionId,
            String content,
            Long userId,
            String username,
            Agent agent,
            List<Skill> agentSkills,
            String modelOverride) {
        sessionService.require(sessionId);

        SseEmitter emitter = createSseEmitter(sessionId);
        Run run = new Run(sessionId);
        // 把发起人挂到 Run 上：handle() 在另一个线程执行，拿不到当前请求上下文，只能靠这里带过去
        run.userId = userId;
        run.username = username;
        // Agent 上下文同样在开局固定（见 Run#agent 的说明）：
        //   agentSkills 为 null 时置成空列表——「Agent 模式下没有技能」是合法状态，
        //   不设它会让 prepare 里的分支误以为没解析过。
        run.agent = agent;
        if (agent != null) {
            run.agentSkills = agentSkills == null ? List.of() : agentSkills;
            run.agentToolWhitelist = resolveAgentToolWhitelist(agent);
        }
        run.modelOverride = modelOverride;
        if (activeRuns.putIfAbsent(sessionId, run) != null) {
            // 上一轮生成尚未结束（例如前端刷新后旧任务仍在后台执行）：拒绝，防止并发生成
            throw new BizException(409, "该会话已有生成任务正在执行，请等待完成后再发送");
        }
        if (!runSlots.tryAcquire()) {
            activeRuns.remove(sessionId);
            throw new BizException(429, "同时进行的生成任务过多，请稍后重试");
        }
        try {
            // 先落库用户消息
            messageService.save(sessionId, "user", content, null, null, null, null, null, null, null);
            // 未命名会话自动用首条消息命名，并刷新会话活跃时间
            sessionService.onMessage(sessionId, content);
        } catch (Exception e) {
            runSlots.release();
            activeRuns.remove(sessionId);
            completeEmitter(run);
            throw e;
        }
        // 发送方首次接入：用自己的 emitter 接入事件流，从第一条开始回放（此时通常还没有事件）
        run.attach(emitter, 0L, 0L, false);
        run.startHeartbeat();
        try {
            executor.execute(() -> handle(run));
        } catch (RuntimeException e) {
            // 线程池已关闭/队列拒绝（如应用正在关闭）：必须自己回收占位与许可，
            // 否则 activeRuns 残留会让该会话永远无法再发起对话，许可泄漏累积到上限后
            // 所有会话的新对话都会报 429「同时进行的生成任务过多」。
            log.error("会话 {} 的生成任务提交失败: {}", sessionId, e.getMessage(), e);
            run.stopHeartbeat();
            activeRuns.remove(sessionId);
            runSlots.release();
            completeEmitter(run);
            throw new BizException(503, "服务正在关闭或繁忙，请稍后重试");
        }
        return emitter;
    }

    /**
     * 解析 Agent 的工具白名单。
     *
     * <p>返回 {@code null} 表示「不限制」，非 null（含空集合）表示「只允许这些」。
     * 这个区分是安全相关的——写反了就会把「一个工具都不给」变成「全部都给」。
     */
    private Set<String> resolveAgentToolWhitelist(Agent agent) {
        if (agent == null || !agentServiceRestrictsTools(agent)) {
            return null;
        }
        String raw = agent.getAllowedTools();
        // 直接在这里解析而不是依赖 AgentService：本类与 AgentService 之间没有依赖关系，
        // 加一条依赖会让构造/注入关系变复杂，而这里需要的只是「把 JSON 读成集合」这一件事。
        return new java.util.LinkedHashSet<>(com.deepseek.harness.business.pojo.vo.AgentJson.parseNames(raw));
    }

    /** Agent 是否对工具做了显式限制（{@code allowed_tools} 非空白）。 */
    private boolean agentServiceRestrictsTools(Agent agent) {
        String raw = agent.getAllowedTools();
        return raw != null && !raw.isBlank();
    }

    /**
     * 续播：会话存在进行中的生成任务时接入其事件流（按游标回放缺失事件，再继续实时增量）；
     * 无进行中任务时立即返回空流结束。
     *
     * <p>等价于 {@code resume(sessionId, 0, 0)}：不带游标时按「新客户端」处理，回放当前可用的全部事件。
     */
    public SseEmitter resume(Long sessionId) {
        return resume(sessionId, 0L, 0L);
    }

    /**
     * 带游标的续播：只回放客户端尚未收到的部分。
     *
     * @param sessionId 会话 id
     * @param cursorRunId 客户端游标所属的运行 id（0/不一致表示「新客户端」，回放本轮全部可用事件）。
     *                    仅靠 seq 不够：seq 在本轮内才有意义，跨轮比较会把内容误判为已收到。
     * @param afterSeq 该运行内客户端已收到的最大事件序号（0 表示没有）
     */
    public SseEmitter resume(Long sessionId, long cursorRunId, long afterSeq) {
        return resume(sessionId, cursorRunId, afterSeq, false);
    }

    /**
     * 带游标与「已持有库内内容」标志的续播。
     *
     * @param sessionId 会话 id
     * @param cursorRunId 客户端游标所属的运行 id（0/不一致表示没有可用游标）
     * @param afterSeq 该运行内客户端已收到的最大事件序号（0 表示没有）
     * @param hasPersistedContent 客户端是否已通过消息列表拿到本轮已落库的内容。
     *        切走再切回时为 true：此时从「已落库水位」续播，避免与库内过程行在界面上叠成两份。
     */
    public SseEmitter resume(Long sessionId, long cursorRunId, long afterSeq, boolean hasPersistedContent) {
        // 无进行中任务时，这里**不立即 complete**。
        //
        // 为什么（这是一个真实泄漏过的地方）：SSE 连接名额的释放是由 Controller
        // 把租约注册到 emitter 的 onCompletion/onTimeout/onError 回调上的。
        // 若在这里就先 complete()，等 Controller 随后注册回调时，emitter 已经完成，
        // 那些回调**永远不会触发** —— 而 Controller 又已经调过 markHandedOver，
        // 拦截器的 afterCompletion 兜底也会跳过。两重保险同时失效，名额裸泄漏。
        //
        // 现象：每切换一次「没有在跑任务」的会话就漏 1 个名额，上限 20，
        // 于是切十几次之后就开始报「同时打开的事件流过多」，但用户明明没开几个页面。
        //
        // 修法：立刻结束的语义交给调用方——Controller 先注册释放回调，再调
        // {@link #completeIfIdle} 收尾。这样无论哪条路径，释放回调都已就位。
        SseEmitter emitter = createSseEmitter(sessionId);
        Run run = activeRuns.get(sessionId);
        if (run == null) {
            // 打标记而不 complete：等 Controller 挂完回调再收尾
            requestIdleClose(emitter);
            return emitter;
        }
        run.attach(emitter, cursorRunId, Math.max(afterSeq, 0L), hasPersistedContent);
        // 续播方接入：确保心跳在运行（此前可能因客户端全部断开而被停掉）
        run.startHeartbeat();
        return emitter;
    }

    /**
     * 「无进行中任务，需要在调用方挂完释放回调后立即结束」的标记键。
     *
     * <p>用 emitter 自身作为 map 的键（同一对象），而不是往 emitter 上塞属性——
     * SseEmitter 没有通用的属性容器，而 WeakHashMap 能在 emitter 被回收后自动清理。
     */
    private final java.util.Map<SseEmitter, Boolean> idleClosePending =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 标记「这个 emitter 一挂完回调就该收尾」。 */
    private void requestIdleClose(SseEmitter emitter) {
        idleClosePending.put(emitter, Boolean.TRUE);
    }

    /**
     * 如果该 emitter 被标记为「无任务」，就立即结束它。
     *
     * <p><b>必须在 Controller 注册完释放回调之后调用</b>：
     * 早于注册会让 onCompletion 永不触发（见 {@link #resume} 的说明）。
     */
    public boolean completeIfIdle(SseEmitter emitter) {
        if (emitter == null) {
            return false;
        }
        if (idleClosePending.remove(emitter) != null) {
            Run.completeQuiet(emitter);
            return true;
        }
        return false;
    }

    /**
     * 创建 SSE emitter：注册 onError 把客户端断连（页面关闭/刷新）当作正常事件处理，
     * 避免底层 IOException 一路冒泡到全局异常处理打印整段堆栈。
     */
    private SseEmitter createSseEmitter(Long sessionId) {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onError(t -> log.info(
                "会话 {} 的 SSE 客户端连接异常，已按断连处理: {}",
                sessionId,
                t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        return emitter;
    }

    /**
     * 把待注入的补充说明写进模型上下文（仅在轮次边界调用）。
     *
     * <p>注入形式是一条 {@code role=user} 消息，并明确标注「这是用户在你执行过程中的补充」。
     * 之所以不直接拼原文：模型需要知道这条消息是<b>中途追加</b>的，应当据此调整后续动作，
     * 而不是把它当成新的独立任务从头再来一遍。
     */
    private void injectSupplements(Run run, List<Map<String, Object>> messages) {
        List<String> batch = new ArrayList<>();
        String item;
        while ((item = run.pendingSupplements.poll()) != null) {
            batch.add(item);
        }
        if (batch.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("【用户在你执行过程中的补充说明】\n");
        sb.append("这不是新任务，请把下面的要求合并进当前正在做的事，").append("并据此调整后续步骤；已经完成的部分不要重做。\n\n");
        for (int i = 0; i < batch.size(); i++) {
            sb.append(i + 1).append(". ").append(batch.get(i)).append("\n");
        }
        messages.add(Map.of("role", "user", "content", sb.toString()));
        log.info("会话 {} 已向模型注入 {} 条补充说明", run.sessionId, batch.size());
        // 通知前端：补充内容已被 agent 接收（用户据此确认自己那句没白说）
        send(run, "supplement_applied", Map.of("count", batch.size()));
    }

    /**
     * 中断指定会话当前正在执行的生成任务。
     *
     * @return 是否存在可中断的任务
     */
    public boolean cancel(Long sessionId) {
        Run run = activeRuns.get(sessionId);
        if (run == null) {
            return false;
        }
        run.token.cancel();
        // 正在等待用户批准的挂起请求按拒绝结束，让 run 线程尽快醒来并随中断收尾
        run.denyAllPendingAsks();
        // 立即结束 SSE 连接，让前端尽快复位；部分内容落库由后台线程完成
        completeEmitter(run);
        return true;
    }

    /**
     * 处理一次 Ask 工具审批。
     *
     * <p>三态语义见 {@link AskAction}。「我来执行」不是拒绝：它会让 agent 认为命令已被处理、
     * 但不认为命令成功——具体由 {@code manualResultText} 明确告知模型「没有输出、不要假设成功」。
     *
     * @param action 三态动作（allow/manual/deny）；为空时按 {@code approved} 推导
     * @param approved 旧协议字段（保留兼容）
     * @param alwaysAllow 批准时置位「本次任务都允许」；<b>远程工具会忽略它</b>
     * @param manualOutput 用户手动执行后粘贴的输出（可为空）
     */
    public void decideTool(
            Long sessionId, Long askId, String action, boolean approved, boolean alwaysAllow, String manualOutput) {
        if (askId == null) {
            throw new BizException(400, "缺少审批请求 id");
        }
        Run run = activeRuns.get(sessionId);
        if (run == null) {
            throw new BizException(409, "当前会话没有等待审批的生成任务");
        }
        PendingAsk ask = run.pendingAsks.get(askId);
        if (ask == null) {
            throw new BizException(409, "该工具请求已被处理或已过期");
        }
        AskAction parsed = AskAction.parse(action, approved);
        if (parsed == AskAction.ALLOW && alwaysAllow) {
            run.trustWrite.set(true);
        }
        run.pendingAsks.remove(askId);
        ask.decided.complete(new Decision(parsed, manualOutput));
    }

    /**
     * 会话当前「正在生成、尚未落库」的内容字符数；无进行中的生成任务时为 0。
     *
     * <p>上下文占用（{@link MessageService#getContext}）只统计已落库消息，流式生成中的正文/思考
     * 要等落库才计入。把该增量补上后，前端在对话过程中轮询占用即可看到占比实时增长。
     */
    public long liveContextChars(Long sessionId) {
        Run run = activeRuns.get(sessionId);
        return run == null ? 0L : run.liveChars();
    }

    /**
     * 生成过程中追加用户补充说明：立刻落库为一条 user 消息，并在下一个轮次边界注入模型上下文。
     *
     * <p>为什么不中断再重发：现实中用户经常是「看着 agent 跑偏，想补一句」——
     * 让它停下来、丢掉已经跑完的探测结果、再重新组织一句话，代价远大于收益。
     * 这里改成「把补充内容挂到后续轮次」，agent 在下一轮就能看到并调整方向。
     *
     * <p>边界条件：本方法只做入队 + 落库 + 广播，<b>不改动正在进行的这次模型调用</b>——
     * 中途改 messages 会影响 tool_calls/tool 的配对，直接把整轮请求弄坏。
     *
     * <p><b>为什么要广播 {@code supplement} 事件</b>：原实现只落库、只回一个不含内容的
     * {@code supplement_applied}（仅 count），于是「用户补了什么」在直播时完全依赖前端本地插行。
     * 一旦用户中途切走会话，本地插行丢失，这句话就只能等本轮结束做一次全量同步才重新出现
     * （正是用户反馈的「追加的提问不见了，过一会儿切一下才出来」）。
     * 广播成一条带内容的业务事件后，它会进事件日志、拿到序号，直播 / 续播回放 / 刷新后拉库
     * 三条路径就都指向同一份内容。事件在落库之后发：前端收到时库里已经有了，
     * 此时若发生对齐（{@code replay_gap} / {@code log_truncated}），拉回来的顺序也是对的。
     *
     * @return 实际入队的补充条数（0 表示无任务在跑，由调用方决定是否提示用户）
     */
    public int supplement(Long sessionId, String content) {
        if (content == null || content.isBlank()) {
            throw new BizException(400, "补充内容不能为空");
        }
        String text = content.trim();
        if (text.length() > MAX_SUPPLEMENT_CHARS) {
            throw new BizException(400, "补充内容过长（上限 " + MAX_SUPPLEMENT_CHARS + " 字符）");
        }
        Run run = activeRuns.get(sessionId);
        if (run == null) {
            return 0;
        }
        long used = run.supplementCount.incrementAndGet();
        run.pendingSupplements.add(text);
        // 只做提示、不做拦截：条数不再设硬上限（见 SUPPLEMENTS_HINT_THRESHOLD 的说明），
        // 但上下文确实会随补充持续增长，超过一定条数时留一行日志便于排查。
        if (used == SUPPLEMENTS_HINT_THRESHOLD) {
            log.info("会话 {} 已追加 {} 条补充说明，注意上下文占用", sessionId, used);
        }
        // 落库：用户能在界面上看到自己补了什么，刷新后也还在（顺序即真实发生顺序）
        messageService.save(sessionId, "user", text, null, null, null, null, null, null, null);
        // 这句已进库：此后切回该会话的客户端拉消息列表就能拿到它，续播不必再回放一次
        run.markPersisted();
        log.info("会话 {} 收到补充说明（第 {} 条，{} 字符），将在下一轮注入", sessionId, used, text.length());
        // 广播给所有在线客户端（含刚接入的续播方）：内容随事件下发，前端不再依赖本地插行。
        // seq 之外带上 index，便于前端在同一轮里保持顺序（并发补充时 order 由服务端定）。
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("content", text);
        event.put("index", used);
        send(run, "supplement", event);
        return 1;
    }

    /** 补充说明的字符上限（一次补充不应变成一篇新需求）。 */
    private static final int MAX_SUPPLEMENT_CHARS = 4000;

    /**
     * 提交「我来执行」后的终端输出，作为后续排查的依据。
     *
     * <p>输出会落进审计表（脱敏后），并在下一次同名工具调用的上下文里被用到。
     * 若当前没有正在运行的生成任务，仍然记录——用户可能事后才粘贴回来。
     */
    public void attachManualOutput(Long sessionId, Long askId, String output) {
        if (output == null || output.isBlank()) {
            return;
        }
        Run run = activeRuns.get(sessionId);
        PendingManual pending = run == null || askId == null ? null : run.pendingManual.get(askId);
        String command = pending == null ? null : pending.command();
        log.info(
                "会话 {} 收到用户手动执行的输出（{} 字符）{}",
                sessionId,
                output.length(),
                command == null ? "" : "，命令：" + abbreviate(command));
        // 落进审计表：即便本轮已结束，事后也能看到「这条命令用户跑了、结果是这个」
        try {
            sshAuditService.attachLatestManualByCommand(sessionId, command, output);
        } catch (Exception e) {
            log.warn("回填手动执行输出到审计表失败: {}", e.getMessage());
        }
        if (run != null) {
            run.pendingManual.remove(askId);
        }
    }

    /**
     * 本会话待用户手动执行的命令清单。
     *
     * <p>解决的真实问题：用户点了「我来执行」后可能切走或忘了跑，而 agent 已经在验证状态，
     * 双方对「命令到底跑没跑」产生错位。清单让用户可以自己核对。
     */
    public List<Map<String, Object>> pendingManual(Long sessionId) {
        Run run = activeRuns.get(sessionId);
        if (run == null || run.pendingManual.isEmpty()) {
            return List.of();
        }
        return run.pendingManual.entrySet().stream()
                .map(e -> {
                    PendingManual p = e.getValue();
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("askId", e.getKey());
                    item.put("toolCallId", p.toolCallId());
                    item.put("toolName", p.toolName());
                    item.put("target", p.target());
                    item.put("command", p.command());
                    return item;
                })
                .toList();
    }

    /** 会话当前是否有正在执行的生成任务。
     *
     * <p>页面刷新/重连后前端据此判断是否应展示「后台仍在生成」提示并轮询最新消息。
     */
    public boolean isRunning(Long sessionId) {
        return activeRuns.containsKey(sessionId);
    }

    private void handle(Run run) {
        try {
            handleInner(run);
        } finally {
            // 兜底：任务结束（含异常/中断）时若有挂起审批未决定，一律按拒绝完成并释放
            run.denyAllPendingAsks();
            // 先停心跳再关连接，避免心跳在连接关闭后又往已 complete 的 emitter 上写
            run.stopHeartbeat();
            // 兜底关闭 SSE：emitter 以 0L（永不超时）创建，任何未被 handleInner 覆盖的异常出口
            // 都必须在这里收尾，否则连接会一直悬挂、前端始终停在「生成中」且收不到任何错误提示
            completeEmitter(run);
            activeRuns.remove(run.sessionId);
            runSlots.release();
            // 对话级版本快照放在最后一步：此时会话已解除占用、SSE 也已收尾，
            // 提交耗时（大仓库可能要几秒）不会让前端多等，也不会让用户紧接着发下一条时撞上 409。
            // 该方法内部全程吞异常：版本管理失败绝不影响本轮对话的结果。
            snapshotAfterTurn(run.sessionId, run.lastMessageId);
            // 无头运行（团队协作）的收尾通知放最后：监听方据此认为「该角色的活干完了」，
            // 此时落库与快照都已完成，它去读库一定读得到完整结果。
            java.util.concurrent.CompletableFuture<Void> finished = run.headlessFinished;
            if (finished != null) {
                finished.complete(null);
            }
        }
    }

    /**
     * 一轮对话结束后打一次本地版本快照（工作区无变更时不产生提交）。
     *
     * <p>为什么放在 {@code handle} 的 finally 而不是正常收尾分支：用户中断、模型报错、落库失败
     * 这些路径下文件很可能已经被改了一半——恰恰是最需要留档的时候。
     *
     * <p>整个方法自己兜住全部异常（包括解析会话/工作区时的 DB 异常），调用方无需关心。
     *
     * @param messageId 本轮落库的助手消息 id（可能为 null，如落库失败或极早中断）：
     *                  写进快照的提交尾注后，前端就能把「本轮改动了 N 个文件」精确挂到该回复下
     */
    private void snapshotAfterTurn(Long sessionId, Long messageId) {
        VersionControlService service = this.versionControlService;
        if (service == null || sessionId == null) {
            return;
        }
        try {
            ChatSession session = sessionService.require(sessionId);
            String workspacePath = workspacePathOf(session);
            if (workspacePath == null) {
                return;
            }
            service.endTurn(sessionId, messageId, session.getTitle(), workspacePath);
        } catch (Exception e) {
            log.warn("会话 {} 的版本快照未能生成（不影响对话）: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 取会话所属工作区的绝对路径；未绑定或不可用时返回 null。
     *
     * <p>委托给 {@link WorkspacePathResolver}：这段「按 workspaceId 查路径」的逻辑在
     * 多处都要用，收在一个只依赖 WorkspaceMapper 的类里比留在本服务中更好找、更好测。
     * 与原实现的语义差异只有一处且更严格：原实现走 {@code workspaceService.require()}，
     * 工作区记录缺失时会抛异常；这里返回 null，让调用方按「没有工作区」处理——
     * 打快照、导出都是附加能力，不该因为一条历史脏数据把对话流程打断。
     */
    private String workspacePathOf(ChatSession session) {
        WorkspacePathResolver resolver = this.workspacePathResolver;
        if (resolver == null || session == null || session.getWorkspaceId() == null) {
            // 单测直接 new 出来的实例没有注入解析器：按「没有工作区」处理即可
            return null;
        }
        return resolver.resolve(session);
    }

    /**
     * 开局准备：解析模型端点、装配初始消息序列与工具定义。
     *
     * <p>单独成方法是为了让调用方用一个 {@code try} 包住全部准备步骤：准备阶段同样可能抛异常
     * （DB 抖动、配置读取失败，尤其 MCP 工具加载会真实建连，单服务器握手最长 120s），
     * 若不兜住，异常会直接冒泡出 {@link #handleInner}，导致 SSE 连接永不 complete。
     */
    private Prepared prepare(Run run) {
        Long sessionId = run.sessionId;
        // 本次对话的模型端点：按发起人（run.userId）取他自己的活跃提供商。
        // handle() 在异步线程里执行，拿不到请求上下文，所以只能靠 Run 上带的 userId。
        // 两条入口都必须把 userId 挂到 Run 上：stream() 用请求里的登录人，
        // runHeadless() 用会话归属人（团队角色会话即建群者）。
        // 只有历史数据 user_id 为 NULL 时才回落到全局配置。
        DeepSeekClient.Endpoint endpoint = providerService.resolveEndpoint(run.userId);
        // 模型覆盖有两个来源，优先级从高到低：
        //   1) run.modelOverride —— 调用方显式指定（群成员面板 / Agent 对话页本次选的模型）；
        //   2) run.agent.defaultModel —— Agent 的默认模型（只有当调用方没指定时才用）。
        // 两者都只替换 model 名：渠道（baseUrl/apiKey）仍用归属人自己的提供商。
        String modelToUse = run.modelOverride;
        if ((modelToUse == null || modelToUse.isBlank()) && run.agent != null) {
            String agentDefault = run.agent.getDefaultModel();
            if (agentDefault != null && !agentDefault.isBlank()) {
                modelToUse = agentDefault;
            }
        }
        if (modelToUse != null && !modelToUse.isBlank()) {
            endpoint = new DeepSeekClient.Endpoint(
                    endpoint.baseUrl(),
                    endpoint.apiKey(),
                    modelToUse.trim(),
                    endpoint.thinking(),
                    endpoint.timeoutSeconds(),
                    endpoint.idleTimeoutSeconds());
        }
        String resolvedModel = endpoint.model();
        ToolContext toolContext = buildToolContext(run);
        List<Map<String, Object>> messages = messageService.buildLlmMessages(sessionId);
        // Agent 模式下先注入「你是什么角色」：位置刻意排在内置能力清单之后、技能之前。
        // 排在技能之前，是因为「角色」回答的是「你是谁」，而技能是「你还要遵守这些细则」——
        // 细则更具体，冲突时应当优先。
        injectAgentPrompt(messages, run.agent);
        // 技能注入分两条路：
        //   · Agent 模式：只注入 Agent 配置里点名的那批（且已复核归属），不掺用户自己的技能——
        //     否则「发布给别人的受限助手」会突然拥有发布者/使用者私人的一堆指令；
        //   · 普通模式：沿用老逻辑（我的 + 历史全局），一行不动。
        if (run.agent != null) {
            injectAgentSkills(messages, run.agentSkills);
            // Agent 的知识库（主目录下的说明/模板/脚本清单）：
            // 排在角色提示与技能之后——它回答的是「你手头有什么材料」，
            // 属于背景资源，与「你是谁」「遵守什么细则」相比优先级更低。
            injectAgentKnowledge(messages, run.agent);
        } else {
            injectEnabledSkills(messages, run.userId);
        }
        // 全局记忆（跨会话的用户偏好）注入为独立 system 消息：放在技能之后，
        // 语义上属于「背景画像」而非「用户规则」，两者冲突时以技能/用户当前要求为准
        injectMemories(messages, run.userId);
        // 工作模式：决定本次「拿到哪些工具、怎么用」，并注入一条执行方式说明。
        // 排在技能/记忆之后——它描述本轮怎么干活，与用户当前指令冲突时让位。
        // 工作模式决定本次「拿到哪些工具、怎么用」，按发起人的配置取
        String workMode = resolveWorkMode(run.userId);
        injectWorkMode(messages, workMode);
        // 本次运行生效的权限在开局即固定：会话级覆盖全局，避免运行中全局被改造成前后不一致
        run.effectivePermission = effectivePermission(sessionId, run.userId, run.agent);
        // 服务器命令审批策略与权限一样在开局固定：按发起人的配置取，不受会话覆盖影响
        run.remotePolicy = resolveRemotePolicy(run.userId);
        Set<String> capabilities = Permissions.capabilitiesFor(run.effectivePermission);
        // 工具集 = 权限允许的类别 ∩ 当前模式允许的工具 ∩ Agent 工具白名单。
        // 三者串联，每一层都只做减法：没有任何一层能把工具加回来。
        List<Map<String, Object>> toolDefs = new ArrayList<>(toolRegistry.definitions(capabilities).stream()
                .filter(def -> WorkModes.allowsTool(workMode, functionNameOf(def)))
                .filter(def -> allowsByAgent(run, functionNameOf(def)))
                .toList());
        // 图片识别工具（recognize_image）属于只读能力，但只在「设置-图片识别」已启用且配置完整时
        // 才下发给模型；未配置时模型看不到该工具，避免它反复调用一个必然失败的工具
        if (!visionAvailable(run.userId)) {
            toolDefs.removeIf(def -> RecognizeImageTool.NAME.equals(functionNameOf(def)));
        }
        // MCP Server 工具随对话动态接入（权限允许写操作时暴露）
        if (capabilities.contains(ToolRegistry.CAP_WRITE)) {
            // Agent 模式下 MCP 工具也要过白名单：它们名字是 mcp__{serverId}__{tool}，
            // 属于「外部进程可执行任意命令」的能力，比内置工具更需要受 Agent 边界约束。
            toolDefs.addAll(mcpManager.toolDefinitions(run.userId).stream()
                    .filter(def -> allowsByAgent(run, functionNameOf(def)))
                    .toList());
        }
        return new Prepared(endpoint, resolvedModel, toolContext, messages, toolDefs);
    }

    /**
     * Agent 工具白名单判定。
     *
     * <p>三种情况：
     *
     * <ul>
     *   <li>不是 Agent 模式（{@code agentToolWhitelist == null}）→ 放行（老逻辑）；</li>
     *   <li>Agent 没限制工具（白名单为 {@code null}）→ 放行；</li>
     *   <li>Agent 限制了工具 → 只放行名单里的名字。</li>
     * </ul>
     *
     * <p>注意「限制成空集合」与「不限制」由 {@code null} 与空集合区分（见 {@code Run#agentToolWhitelist}），
     * 因此这里用 {@code != null} 判断而不是 {@code isEmpty()}——
     * 写反了就会让「一个工具都不给」变成「全都给」。
     */
    private boolean allowsByAgent(Run run, String toolName) {
        if (run.agent == null) {
            return true;
        }
        Set<String> whitelist = run.agentToolWhitelist;
        if (whitelist == null) {
            return true;
        }
        return toolName != null && whitelist.contains(toolName);
    }

    /**
     * 注入 Agent 的角色提示（作为一条额外 system 消息）。
     *
     * <p>空提示不注入空消息（白占上下文预算），与 {@link #injectMemories} 的处理一致。
     * 包内可见以便单测直接断言注入位置与内容——提示词链路最容易「静默失效」。
     */
    void injectAgentPrompt(List<Map<String, Object>> messages, Agent agent) {
        if (agent == null) {
            return;
        }
        String prompt = agent.getSystemPrompt();
        if (prompt == null || prompt.isBlank()) {
            return;
        }
        messages.add(1, Map.of("role", "system", "content", prompt.trim()));
    }

    /**
     * 注入 Agent 指定的技能（已由 {@code AgentService#resolveSkills} 复核过归属）。
     *
     * <p>与 {@link #injectEnabledSkills} 的差别只有「技能从哪来」：
     * 那边是「用户自己的启用技能」，这边是「Agent 配置里点名的那些」。
     * 文案保持同一套措辞，让模型在不同模式下看到的是同一种表达方式。
     */
    void injectAgentSkills(List<Map<String, Object>> messages, List<Skill> skills) {
        if (skills == null || skills.isEmpty()) {
            return;
        }
        List<Map<String, Object>> injected = new ArrayList<>(skills.size());
        for (Skill skill : skills) {
            StringBuilder text = new StringBuilder();
            text.append("你已启用技能「").append(skill.getName()).append("」。");
            if (skill.getDescription() != null && !skill.getDescription().isBlank()) {
                text.append("简介：").append(skill.getDescription().trim()).append("。");
            }
            if (skill.getInstruction() != null && !skill.getInstruction().isBlank()) {
                text.append("\n技能要求：\n").append(skill.getInstruction().trim());
            }
            injected.add(Map.of("role", "system", "content", text.toString()));
        }
        // 与 injectEnabledSkills 同一插入点：紧随默认系统提示之后
        messages.addAll(1, injected);
    }

    /**
     * 注入 Agent 的**开场说明**：它是谁、手头有哪些资料、该怎么干活。
     *
     * <h2>为什么需要这一段</h2>
     *
     * <p>没有它时，模型只看到 {@code systemPrompt} 里那几句角色描述，
     * 不知道自己的沙箱里躺着哪些脚本、规范、模板——于是「配了个 Agent」与
     * 「换了个提示词的普通对话」没有区别，最典型的症状就是：
     * 用户明明放了 {@code build.sh}，Agent 却不会去用它，而是从头瞎猜。
     *
     * <h2>三段式结构</h2>
     *
     * <ol>
     *   <li><b>你是谁</b>：Agent 名称 + 简介（有的话）；</li>
     *   <li><b>你的工作目录</b>：说明会话沙箱是当前工作区、知识文件已复制进来、
     *       可以先 {@code list_files} 看清有什么再动手；</li>
     *   <li><b>知识库正文</b>：文件清单 + 每个文本文件的内容（由 describeAgentDir 产出）。</li>
     * </ol>
     *
     * <p>第 2 段是关键：上一版只把知识库以「文本」形式给模型，却没告诉它
     * <b>这些文件在它的工作目录里、可以直接执行</b>。模型于是只把内容当背景知识读，
     * 不会想到去跑那个脚本。明确点出来之后，它才会先看目录、再复用现成脚本。
     *
     * <p>容错：读不到知识库就只注入前两段（角色与工作目录说明）；
     * 连角色都没有时什么都不注入。绝不让一次目录读取失败打断整轮对话。
     *
     * <p>包内可见以便单测直接断言注入内容（提示词链路最容易「静默失效」）。
     */
    void injectAgentKnowledge(List<Map<String, Object>> messages, Agent agent) {
        if (agent == null || agent.getId() == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("## 你是谁\n\n");
        sb.append("你是「")
                .append(
                        agent.getName() == null || agent.getName().isBlank()
                                ? "Agent " + agent.getId()
                                : agent.getName())
                .append("」");
        if (agent.getDescription() != null && !agent.getDescription().isBlank()) {
            sb.append("：").append(agent.getDescription().trim());
        }
        sb.append("。\n\n");

        sb.append("## 你的工作目录\n\n");
        sb.append("当前会话有独立的工作目录，你的文件与命令工具都作用在这里面。\n");
        sb.append("该目录里**已经放好了这个 Agent 的知识文件**（脚本、规范、模板等），" + "它们是为你准备的现成材料。\n\n");
        sb.append("动手前先用 `list_files` 看一眼有哪些文件；\n");
        sb.append("如果有现成的脚本或模板，**优先直接使用**（用 `run_command` 执行、" + "或按模板产出），不要重新发明一遍。\n");
        sb.append("需要长期复用的东西写进工作目录下的文件，不要只留在对话里。\n");

        String knowledge = null;
        try {
            knowledge = agentWorkspaceService.describeAgentDir(agent.getId());
        } catch (Exception ex) {
            log.warn("读取 Agent {} 的知识库失败，本次只注入角色说明: {}", agent.getId(), ex.getMessage());
        }
        if (knowledge != null && !knowledge.isBlank()) {
            sb.append('\n').append(knowledge.trim()).append('\n');
        }

        messages.add(Map.of("role", "system", "content", sb.toString().trim()));
    }

    private void handleInner(Run run) {
        Long sessionId = run.sessionId;
        long start = System.currentTimeMillis();
        Prepared prepared;
        try {
            prepared = prepare(run);
        } catch (Exception e) {
            // 准备阶段失败：必须发 error 并关闭连接，否则前端只能靠刷新页面才知悉（观感是「什么都没发生」）
            log.error("会话 {} 的准备阶段失败，本次生成已终止: {}", sessionId, e.getMessage(), e);
            send(run, "error", Map.of("message", errorMessage(e)));
            completeEmitter(run);
            return;
        }
        DeepSeekClient.Endpoint endpoint = prepared.endpoint();
        String resolvedModel = prepared.resolvedModel();
        ToolContext toolContext = prepared.toolContext();
        List<Map<String, Object>> messages = prepared.messages();
        List<Map<String, Object>> toolDefs = prepared.toolDefs();

        // 本轮对话开始：确保该工作区的本地版本仓库存在（首次即「初始时执行 git init」），
        // 并在仓库为空时补一次基线快照——这样本轮的改动才有「改之前长什么样」可以对比。
        // 该调用内部吞掉全部异常：没装 git / 目录不可写只会记一条日志，不影响本轮对话。
        beginVersionTurn(sessionId, toolContext);

        // 跨轮次的展示状态（steps 为「当前轮」已产生的思考行，按轮收束后清空）
        StringBuilder reasoningBuf = new StringBuilder();
        StringBuilder streamedText = new StringBuilder();
        List<Map<String, Object>> steps = new ArrayList<>();
        AtomicBoolean reasoningStarted = new AtomicBoolean(false);
        AtomicBoolean reasoningEnded = new AtomicBoolean(false);
        AtomicBoolean messageStarted = new AtomicBoolean(false);
        AtomicLong firstTokenAt = new AtomicLong(-1);
        long toolTotalMs = 0;
        long aggPrompt = 0;
        long aggCompletion = 0;
        long aggCacheHit = 0;
        long aggCacheMiss = 0;
        boolean cacheKnown = false; // 模型是否上报过缓存字段（未上报时不可显示 0%）
        int rounds = 0;
        int reasonedSteps = 0; // 累计思考行数（跨过程行，用于会话统计）
        boolean anyToolDone = false; // 本轮是否至少执行过一次工具
        String finalContent = "";
        String finalReasoningJson = null; // 最终轮思考（紧贴最终正文展示）
        boolean cancelled = false;
        /** 异常中途终止时的错误说明：非 null 表示本次是「失败收尾」，需先落库已生成内容再报错。 */
        String failureMessage = null;

        try {
            // 工具调用循环：模型要求工具时执行并回传，最多 maxRounds 轮
            int maxRounds = effectiveMaxToolRounds();
            while (rounds < maxRounds) {
                if (run.token.isCancelled()) {
                    throw new DeepSeekClient.CancelledException();
                }
                rounds++;
                // 每轮重置远程命令计数：上限是「单轮」粒度，不是整个会话
                run.remoteCallsInRound.set(0);
                // 轮次边界标记：前端据此把实时增量按“模型轮”分组，直播与落库后的过程式展示一致
                send(run, "round_start", Map.of("index", rounds));
                // 用户在上一轮执行期间追加的补充说明：在这里注入最安全——
                // 此时上一轮的 tool_calls 与 tool 结果已成对写进 messages，插入一条 user 消息
                // 不会破坏配对关系；模型在本次调用就能看到并调整方向。
                injectSupplements(run, messages);
                ToolRound round = callModel(
                        run,
                        endpoint,
                        messages,
                        toolDefs,
                        reasoningBuf,
                        streamedText,
                        steps,
                        reasoningStarted,
                        reasoningEnded,
                        messageStarted,
                        firstTokenAt);
                long roundPrompt = longOf(round.usage(), "prompt_tokens");
                aggPrompt += roundPrompt;
                aggCompletion += longOf(round.usage(), "completion_tokens");
                long[] roundCache = cacheTokensOf(round.usage(), roundPrompt);
                if (roundCache != null) {
                    aggCacheHit += roundCache[0];
                    aggCacheMiss += roundCache[1];
                    cacheKnown = true;
                }

                // 收束本轮思考（把未成行的剩余思考补成一步）并切出「本轮思考」片段，
                // 供按轮次落库：思考紧贴本轮播报与工具，正文与过程真正穿插
                flushLeftoverReasoning(run, steps, reasoningBuf);
                List<Map<String, Object>> roundSteps = new ArrayList<>(steps);
                steps.clear();
                reasonedSteps += roundSteps.size();
                String roundReasoningJson = reasoningJson(roundSteps);

                if (round.calls().isEmpty()) {
                    // 模型直接给出正文：最终轮（思考片段随最终正文一并保存）
                    finalContent = round.content();
                    finalReasoningJson = roundReasoningJson;
                    break;
                }

                // 记录含工具调用的 assistant 过程行：播报文字/本轮思考已随行保存（供前端过程式展示）。
                // tool_calls 里带着模型这次传的完整参数（write_file 就是整份文件内容），是最容易
                // 撑爆列容量的一处：先按结构瘦身（保留 id/name，压缩 arguments），保证 JSON 仍然合法、
                // 与随后的 tool 消息成对；超长参数不落库也不会让本轮失败。
                List<Map<String, Object>> persistedCallDefs = slimCallDefs(round.callDefs());
                String callJson = writeJson(persistedCallDefs);
                ChatMessage processRow =
                        saveProcessRow(run, sessionId, round, resolvedModel, roundReasoningJson, callJson);
                // 本轮的播报正文/思考已随该行落库并计入上下文占用：清零实时增量，避免重复计入
                run.resetLiveChars();
                // assistant 过程行加入本轮模型历史（同样用瘦身后的参数，避免把巨量参数反复回传上游）
                messages.add(Map.of(
                        "role",
                        "assistant",
                        "content",
                        round.content() == null ? "" : round.content(),
                        "tool_calls",
                        persistedCallDefs));

                // 逐个执行工具并回传结果；工具卡逐个回填到该过程行，中断时已执行部分也不丢失
                List<Map<String, Object>> roundCards = new ArrayList<>();
                for (int i = 0; i < round.calls().size(); i++) {
                    if (run.token.isCancelled()) {
                        throw new DeepSeekClient.CancelledException();
                    }
                    DeepSeekClient.ToolCallRef call = round.calls().get(i);
                    String title = toolTitle(call.name(), call.arguments());
                    // run_command 的完整命令文本：随工具卡事件与落库下发，供前端「查看完整命令」弹窗展示
                    String command = commandOf(call.name(), call.arguments());
                    // 写类工具的改动预览：Ask 模式批准前展示（只读计算，失败降级为无预览）
                    String preview = previewOf(call.name(), call.arguments(), toolContext);
                    // 单轮远程命令数上限：缓解审批疲劳。
                    // 真实风险不是黑客攻击，而是用户连续点十几次「允许」后开始无脑点——
                    // 分轮之后每次决策的注意力都能维持，也给了用户中途叫停的机会。
                    // 策略为「统一允许」时没人需要点按钮，人因保护失去意义，改用更高的安全阀上限。
                    if (isRemoteClass(call.name())) {
                        int roundLimit = RemotePolicies.ALLOW_ALL.equals(run.remotePolicy)
                                ? MAX_REMOTE_CALLS_PER_ROUND_AUTO
                                : MAX_REMOTE_CALLS_PER_ROUND;
                        long used = run.remoteCallsInRound.getAndIncrement();
                        if (used >= roundLimit) {
                            String limitText = "本轮已连续处理 " + roundLimit
                                    + " 条远程命令，为保证每条都得到充分审核，本轮不再继续。"
                                    + "请先向用户说明当前进展与下一步计划，等用户确认后再继续操作。";
                            log.info("会话 {} 触发单轮远程命令数上限（{} 条）", sessionId, roundLimit);
                            sendTool(run, call.id(), call.name(), title, "denied", 0, limitText, command);
                            Map<String, Object> limitCard = new LinkedHashMap<>();
                            limitCard.put("id", call.id());
                            limitCard.put("name", call.name());
                            limitCard.put("title", title);
                            limitCard.put("status", "denied");
                            limitCard.put("detail", limitText);
                            if (command != null) {
                                limitCard.put("command", command);
                            }
                            roundCards.add(limitCard);
                            saveToolResult(run, sessionId, call.id(), limitText);
                            messages.add(Map.of("role", "tool", "tool_call_id", call.id(), "content", limitText));
                            continue;
                        }
                    }

                    // Ask 模式：写类工具执行前等用户逐次批准；拒绝/超时则跳过执行并回传拒绝原因
                    Approval approval = askIfNeeded(run, call, title, command, preview);
                    if (!approval.allowed()) {
                        String denied = approval.reason();
                        log.warn("会话 {} 工具被拒绝执行: {} ({}): {}", sessionId, call.name(), title, denied);
                        sendTool(run, call.id(), call.name(), title, "denied", 0, denied, command);
                        Map<String, Object> deniedCard = new LinkedHashMap<>();
                        deniedCard.put("id", call.id());
                        deniedCard.put("name", call.name());
                        deniedCard.put("title", title);
                        deniedCard.put("status", "denied");
                        deniedCard.put("detail", denied);
                        if (command != null) {
                            deniedCard.put("command", command);
                        }
                        if (preview != null) {
                            deniedCard.put("preview", preview);
                        }
                        roundCards.add(deniedCard);
                        // 审计留痕：executor=denied。远程命令「被拒绝」这件事同样要可追溯——
                        // 否则总结里只有 agent 执行过的条目，看不出「有哪些命令被拦下来了」。
                        if (isRemoteClass(call.name()) && command != null && !command.isBlank()) {
                            try {
                                sshAuditService.markDenied(
                                        sessionId,
                                        toolContext.serverId(),
                                        previewTargetOf(call.name(), toolContext),
                                        command,
                                        denied);
                            } catch (Exception e) {
                                log.warn("记录远程命令拒绝审计失败: {}", e.getMessage());
                            }
                        }
                        // 落库 tool 结果消息并回传模型，让模型知道该调用未被批准
                        saveToolResult(run, sessionId, call.id(), denied);
                        messages.add(Map.of("role", "tool", "tool_call_id", call.id(), "content", denied));
                        continue;
                    }

                    // 用户选择「我来执行」：agent 不执行命令，但要给出明确、不含歧义的说明后继续排查。
                    // 关键是不能让模型以为「命令已成功」——否则它会基于错误前提往下推。
                    if (approval.decision() != null && approval.decision().action() == AskAction.MANUAL) {
                        String manualText = manualResultText(
                                call.name(), command, approval.decision().manualOutput());
                        log.info("会话 {} 的工具由用户手动执行（agent 未执行）: {} ({})", sessionId, call.name(), title);
                        // 审计留痕：executor=manual。这是「会话结束总结」能区分
                        // 「agent 干了什么」与「用户自己干了什么」的唯一依据
                        if (isRemoteClass(call.name()) && command != null && !command.isBlank()) {
                            try {
                                sshAuditService.markManualPending(
                                        sessionId,
                                        toolContext.serverId(),
                                        previewTargetOf(call.name(), toolContext),
                                        command);
                            } catch (Exception e) {
                                log.warn("记录手动执行审计失败: {}", e.getMessage());
                            }
                        }
                        // 登记到挂起清单，供前端提醒用户「这条命令还没跑」/「已跑请回填输出」。
                        // key 与 value.askId 都必须是审批时下发的那个 askId：
                        // 前端回填输出时只带得回 askId，用别的序号（如 run.askSeq 自增）会永远查不到记录。
                        Long manualAskId = approval.askId();
                        if (manualAskId != null) {
                            run.pendingManual.put(
                                    manualAskId,
                                    new PendingManual(
                                            call.id(),
                                            call.name(),
                                            previewTargetOf(call.name(), toolContext),
                                            command,
                                            manualAskId));
                        }
                        // 卡片事件要带上 askId：用户据此回填终端输出（缺了它回填按钮点了没反应）
                        sendTool(run, call.id(), call.name(), title, "manual", 0, manualText, command, manualAskId);
                        Map<String, Object> manualCard = new LinkedHashMap<>();
                        manualCard.put("id", call.id());
                        manualCard.put("name", call.name());
                        manualCard.put("title", title);
                        manualCard.put("status", "manual");
                        if (manualAskId != null) {
                            manualCard.put("askId", manualAskId);
                        }
                        manualCard.put("detail", manualText);
                        if (command != null) {
                            manualCard.put("command", command);
                        }
                        if (preview != null) {
                            manualCard.put("preview", preview);
                        }
                        roundCards.add(manualCard);
                        saveToolResult(run, sessionId, call.id(), manualText);
                        messages.add(Map.of("role", "tool", "tool_call_id", call.id(), "content", manualText));
                        continue;
                    }
                    long toolStart = System.currentTimeMillis();
                    // 图片识别：待识别图片的引用**要随 running 事件一起下发**。
                    // 识别本身要十几秒（大图甚至更久），若只在 done 时给，用户在「执行中…」
                    // 这段时间里什么都点不开——而那恰恰是他最想确认「它到底在看哪张图」的时候。
                    List<Map<String, Object>> imageRefs = imageRefsOf(call.name(), call.arguments(), run.userId);
                    sendTool(run, call.id(), call.name(), title, "running", 0, null, command, null, imageRefs);

                    ToolResult result = executeTool(run, call, toolContext);
                    long toolMs = System.currentTimeMillis() - toolStart;
                    toolTotalMs += toolMs;
                    anyToolDone = true;
                    // 审计日志：记录会话内的每次工具执行（含参数摘要与耗时），便于事后追溯
                    log.info(
                            "会话 {} 工具执行: {} {} -> {}ms，结果{}",
                            sessionId,
                            call.name(),
                            abbreviate(call.arguments()),
                            toolMs,
                            result.ok() ? "成功" : "失败");

                    // 超长工具结果在这里就截断（而不是等到落库/发 SSE 时才发现）：SSE 事件日志、
                    // 模型上下文、数据库三处共用这份文本，任一处失控都足以让本轮崩掉
                    String detail = truncateToolResult(run, call.name(), result.content());
                    String duration = String.format("%.1fs", toolMs / 1000.0);
                    sendTool(run, call.id(), call.name(), title, "done", toolMs, detail, command, null, imageRefs);

                    Map<String, Object> card = new LinkedHashMap<>();
                    card.put("id", call.id());
                    card.put("name", call.name());
                    card.put("title", title);
                    card.put("status", "done");
                    card.put("duration", duration);
                    card.put("detail", detail);
                    if (command != null) {
                        card.put("command", command);
                    }
                    if (preview != null) {
                        card.put("preview", preview);
                    }
                    if (imageRefs != null) {
                        // 落库时同样带这份引用：刷新/切会话后历史卡片仍能点开原图
                        card.put("images", imageRefs);
                    }
                    roundCards.add(card);
                    // 落库 tool 结果消息（失败只提示不中断：工具已经真的执行完了，
                    // 不能因为一条过程记录存不下就丢掉整轮结果）
                    saveToolResult(run, sessionId, call.id(), detail);
                    // 回传模型：超长时末尾已带「改用分段方式」的引导（见 truncateToolResult），
                    // 模型据此可改走 read_file(offset/limit) 或分批写入，而不是继续灌大内容
                    messages.add(Map.of("role", "tool", "tool_call_id", call.id(), "content", detail));
                }
                // 工具卡整轮一次性落库：此前是「每执行完一个就重写全部已累积卡片」，
                // 一轮 N 个工具会写 N 次且第 k 次写前 k 张卡（总写入量 O(N²)）。
                // 现在只在轮内全部执行完后更新一次（单个工具失败不影响其余卡片的落库）。
                if (processRow != null && !roundCards.isEmpty()) {
                    fitAndUpdateTools(run, processRow.getId(), roundCards);
                }
                // 本轮过程行（思考 + 工具卡）已落库：推进「已落库水位」，
                // 使切走再回来的客户端从库内容之后接着播，而不是把这一整轮重放一遍。
                run.markPersisted();
            }

            // 轮次耗尽：模型始终没有收敛到「直接给正文」。这里必须明确告知用户——
            // 否则界面只看到本轮以 done 结束却没有任何内容，观感就是「莫名中断」。
            if (rounds >= maxRounds) {
                String limitNotice =
                        "已达到本轮最大工具调用轮次（" + maxRounds + " 轮）仍未得出结论，已停止继续调用工具。可回复「继续」让模型接着做，" + "或把任务拆成更小的步骤。";
                log.warn("会话 {} 达到最大工具轮次 {} 仍未收敛，强制收尾", sessionId, maxRounds);
                notifyNotice(run, limitNotice);
            }

            // 收尾思考（若有未结束的思考流）
            reasoningEnd(run, reasoningStarted, reasoningEnded, reasoningBuf, steps);
        } catch (DeepSeekClient.CancelledException e) {
            // 用户主动中断：把已有内容落库，避免刷新后丢失
            cancelled = true;
            log.info("会话 {} 的生成被用户中断", sessionId);
        } catch (Exception e) {
            // 打全堆栈：此前只打 message，排查时拿不到抛出点（「莫名中断」难定位的根源之一）
            log.error("对话流式处理失败: {}", e.getMessage(), e);
            // 不在这里直接 return：先让下面的收尾逻辑把已生成的内容落库，
            // 否则「跑了很久后失败」会让用户此前看到的内容在刷新后凭空消失。
            failureMessage = errorMessage(e);
        }

        // ---- 收尾：正常完成 / 中断 / 失败都尽量把已有内容落库 ----
        long totalMs = System.currentTimeMillis() - start;
        String content;
        if (failureMessage != null) {
            // 失败收尾：保留已流式产出的正文（思考片段已随最终行保存）
            content = streamedText.toString();
            if (content.isBlank()) {
                content = "(本轮未产生回复)";
            }
        } else if (cancelled) {
            content = streamedText.toString();
            if (content.isBlank() && reasonedSteps == 0 && !anyToolDone) {
                // 尚未产生任何可保存内容（例如刚发出即被中断）
                completeEmitter(run);
                return;
            }
            if (content.isBlank()) {
                content = "（生成已中断）";
            }
        } else {
            content = finalContent.isBlank() && anyToolDone
                    ? "（本轮通过工具完成操作）"
                    : finalContent.isBlank() ? "（模型未返回内容）" : finalContent;
        }

        // 无头运行（团队协作）需要拿到这轮的真实结果，而不是去猜 SSE 事件流：
        // 取消与失败要分开记录，因为「用户主动停」和「跑挂了」在调度侧的处理完全不同。
        run.finalContent = content;
        run.failureMessage = failureMessage;
        run.cancelledByUser = cancelled;

        Map<String, Object> statsMap = buildStats(
                aggPrompt,
                aggCompletion,
                aggCacheHit,
                aggCacheMiss,
                cacheKnown,
                start,
                firstTokenAt.get(),
                reasonedSteps,
                rounds,
                toolTotalMs,
                totalMs);

        try {
            ChatMessage assistantMsg = messageService.save(
                    sessionId,
                    "assistant",
                    content,
                    resolvedModel,
                    finalReasoningJson,
                    null,
                    writeJson(statsMap),
                    null,
                    null,
                    null);

            // 记录本轮回复的消息 id：版本快照的提交尾注要用它，
            // 前端据此把「本轮改动了 N 个文件」挂到产生改动的那条回复下。
            // 前端据此把「本轮改动了 N 个文件」挂到产生改动的那条回复下。
            run.lastMessageId = assistantMsg.getId();

            // token 消耗入库（后台统计的数据来源）。
            // 放在收尾处是因为要拿到 messageId 才能把消耗挂到具体那条回复上；
            // 记的是本轮累计值（一轮里几十次工具调用已汇总）。
            if (aggPrompt > 0 || aggCompletion > 0) {
                tokenUsageService.record(
                        sessionId,
                        sessionUuidOf(sessionId),
                        assistantMsg.getId(),
                        run.userId,
                        run.username,
                        resolvedModel,
                        providerNameOf(),
                        aggPrompt,
                        aggCompletion,
                        aggCacheHit,
                        totalMs);
            }

            // 最终回复（含已中断/失败时的部分内容）已落库：清零实时增量
            run.resetLiveChars();

            if (failureMessage != null) {
                // 失败收尾：内容已落库（刷新可见），但仍要明确告知本轮是失败的
                send(run, "error", Map.of("message", failureMessage));
            } else if (!cancelled) {
                // 收尾：若无正文消息事件（纯思考无正文），补发空正文
                if (reasoningStarted.get() && !messageStarted.get()) {
                    messageStarted.set(true);
                    send(run, "message_start", Map.of());
                }
                send(run, "stats", statsMap);
                // 远程操作总结：由代码从审计表确定性生成（不是模型自述），随本轮结束下发给前端展示。
                // 只有本次会话真的执行过远程命令时才发，避免普通对话多出一条无意义的事件。
                // 必须在 done 之前下发：前端收到 done 即结束本轮，之后再发就没人处理了。
                sendSshSummary(run, sessionId);
                send(run, "done", Map.of("messageId", assistantMsg.getId()));
            } else {
                send(run, "stopped", Map.of("messageId", assistantMsg.getId()));
            }
        } catch (Exception e) {
            // 收尾落库失败（已重试过的瞬时故障，或极端超长）：仍然走完收尾事件，
            // 否则前端会永远停在「生成中」且收不到终止信号
            log.error("会话 {} 收尾落库失败: {}", sessionId, e.getMessage(), e);
            notifyDbDegrade(run, "本轮回复未能保存到历史记录（" + brief(e) + "），页面上的内容刷新后可能丢失，建议及时复制留存。");
            finishAfterSaveFailure(run, failureMessage, cancelled, statsMap, reasoningStarted, messageStarted);
        } finally {
            completeEmitter(run);
        }
    }

    /**
     * 最终回复落库失败后的收尾：照常下发终止事件（messageId 为空），让前端结束「生成中」状态。
     *
     * <p>若不发终止事件，前端只能靠刷新页面才发现后台任务已结束（观感是「凭空中断、什么都没说」），
     * 这正是需要避免的体验。此处刻意发送 {@code done}/{@code stopped} 而非 {@code error}：
     * 内容确实生成完了，只是没能持久化，用户已在页面上看到结果，不应被判定为「本轮失败」。
     */
    private void finishAfterSaveFailure(
            Run run,
            String failureMessage,
            boolean cancelled,
            Map<String, Object> statsMap,
            AtomicBoolean reasoningStarted,
            AtomicBoolean messageStarted) {
        if (failureMessage != null) {
            send(run, "error", Map.of("message", failureMessage));
            return;
        }
        if (reasoningStarted.get() && !messageStarted.get()) {
            messageStarted.set(true);
            send(run, "message_start", Map.of());
        }
        if (cancelled) {
            send(run, "stopped", Map.of());
        } else {
            send(run, "stats", statsMap);
            send(run, "done", Map.of());
        }
    }

    /** 一次模型调用：返回该轮正文、工具调用列表与 usage。 */
    private ToolRound callModel(
            Run run,
            DeepSeekClient.Endpoint endpoint,
            List<Map<String, Object>> messages,
            List<Map<String, Object>> toolDefs,
            StringBuilder reasoningBuf,
            StringBuilder streamedText,
            List<Map<String, Object>> steps,
            AtomicBoolean reasoningStarted,
            AtomicBoolean reasoningEnded,
            AtomicBoolean messageStarted,
            AtomicLong firstTokenAt) {
        StringBuilder contentBuf = new StringBuilder();
        AtomicReference<Map<String, Object>> usage = new AtomicReference<>();
        List<DeepSeekClient.ToolCallRef> calls = new ArrayList<>();

        DeepSeekClient.StreamOutcome outcome = deepSeekClient.streamChat(
                endpoint,
                messages,
                toolDefs,
                delta -> {
                    if (delta.reasoning() != null) {
                        if (!reasoningStarted.get()) {
                            reasoningStarted.set(true);
                            send(run, "reasoning_start", Map.of("summary", "深度思考中…"));
                        }
                        appendReasoning(run, steps, reasoningBuf, delta.reasoning());
                        // 思考增量不计入上下文占用：组装模型消息时只发 content + tool_calls，
                        // reasoning 从不发给模型（见 MessageService#getContext 的统计口径）。
                        // 计进去会让占用条随思考过程虚涨，而真实上下文并没有变大。
                    }
                    if (delta.content() != null) {
                        if (reasoningStarted.get() && !reasoningEnded.get()) {
                            reasoningEnded.set(true);
                            send(run, "reasoning_end", Map.of());
                        }
                        if (!messageStarted.get()) {
                            messageStarted.set(true);
                            send(run, "message_start", Map.of());
                        }
                        if (firstTokenAt.get() < 0) {
                            firstTokenAt.set(System.currentTimeMillis());
                        }
                        contentBuf.append(delta.content());
                        streamedText.append(delta.content());
                        // 正文增量计入「尚未落库」的实时占用（落库后清零）
                        run.addLiveChars(delta.content().length());
                        send(run, "message_delta", Map.of("text", delta.content()));
                    }
                },
                calls::add,
                usage::set,
                // 重试提示：等待响应头超时后会自动重连重试，必须让用户看到「不是卡住了」
                notice -> send(run, "notice", Map.of("message", notice)),
                run.token);

        if (outcome.interrupted()) {
            // 静默断流：上游没给结束信号就关了连接。已收到的正文/思考保留（收尾会照常落库），
            // 但必须作为「异常结束」上报，否则用户只会看到回复莫名截断而无任何提示。
            throw new BizException(502, "模型响应在结束前被中断（未收到结束标记，连接可能被网关或网络中断）。已保留本次已生成的内容，可重试或继续对话。");
        }
        if (outcome.truncated()) {
            // 达到输出长度上限：内容不完整，明确告知而不是让用户以为答完了
            log.warn("会话 {} 的模型输出达到长度上限被截断（finish_reason=length）", run.sessionId);
            send(run, "notice", Map.of("message", "本次输出达到模型长度上限，内容可能被截断。可回复「继续」让模型接着输出。"));
        }
        return new ToolRound(contentBuf.toString(), calls, buildCallDefs(calls), usage.get());
    }

    private void reasoningEnd(
            Run run,
            AtomicBoolean reasoningStarted,
            AtomicBoolean reasoningEnded,
            StringBuilder reasoningBuf,
            List<Map<String, Object>> steps) {
        if (reasoningStarted.get() && !reasoningEnded.get()) {
            flushReasoning(run, steps, reasoningBuf);
            reasoningEnded.set(true);
            send(run, "reasoning_end", Map.of());
        }
    }

    /** 轮次边界收束：把缓冲区未成行的思考补成一步（与 reasoningEnd 的区别：不发送 reasoning_end）。 */
    private void flushLeftoverReasoning(Run run, List<Map<String, Object>> steps, StringBuilder reasoningBuf) {
        flushReasoning(run, steps, reasoningBuf);
    }

    /** 单轮思考 JSON（仅 summary+steps，前端将其与同轮正文/工具一并展示）。 */
    private String reasoningJson(List<Map<String, Object>> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        Map<String, Object> reasoning = new LinkedHashMap<>();
        reasoning.put("summary", "思考 " + steps.size() + " 步");
        reasoning.put("steps", steps);
        return fitDbText(writeJson(reasoning));
    }

    /**
     * 一轮对话开始前的版本管理准备（幂等、失败可忽略）。
     *
     * <p>放在 {@code prepare()} 成功之后：此时工作区已解析出来（{@code toolContext.root()}），
     * 而准备阶段本身失败时不该留下任何仓库副作用。
     */
    private void beginVersionTurn(Long sessionId, ToolContext toolContext) {
        VersionControlService service = this.versionControlService;
        if (service == null || toolContext == null || toolContext.root() == null) {
            return;
        }
        try {
            service.beginTurn(sessionId, toolContext.root().toString());
        } catch (Exception e) {
            log.warn("会话 {} 的版本基线准备未能完成（不影响对话）: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 执行模型请求的工具。
     *
     * <p><b>执行侧必须再按本次运行生效的权限复检一次能力类别</b>：按权限过滤下发的工具定义只是
     * 「不给模型看」，并不能保证模型不会输出未下发的工具名（幻觉、多轮历史里残留的工具名，
     * 或被工作区文件内容 prompt injection 诱导）。若此处不复检，只读/禁止权限下的写类工具
     * 会被直接执行且绕过审批门控（{@link #askIfNeeded} 只在 Ask 模式下要求审批），
     * 反而比 Ask 更宽松 —— 即 fail-open。故此处对越权调用与未知权限一律拒绝执行。
     *
     * <p>包内可见（而非 private）以便同包单测直接驱动该门控（见 ChatStreamServiceToolPermissionTest）。
     */
    ToolResult executeTool(Run run, DeepSeekClient.ToolCallRef call, ToolContext ctx) {
        JsonNode args;
        try {
            args = objectMapper.readTree(
                    call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments());
            if (!args.isObject()) args = objectMapper.createObjectNode();
        } catch (Exception e) {
            args = objectMapper.createObjectNode();
        }
        // fail-closed：未知/空权限 → capabilitiesFor 返回空集合 → 一律不执行
        Set<String> capabilities = Permissions.capabilitiesFor(run.effectivePermission);
        Tool tool = toolRegistry.get(call.name());
        if (tool != null) {
            if (!capabilities.contains(tool.capability())) {
                return rejectByPermission(run, call.name(), "capability=" + tool.capability());
            }
            try {
                return tool.execute(ctx, args);
            } catch (RuntimeException e) {
                log.warn("工具 {} 执行失败: {}", call.name(), e.getMessage());
                return ToolResult.error("工具执行失败: " + e.getMessage());
            }
        }
        // MCP Server 动态工具：经 McpManager 调用。MCP 工具均属写类（见 isWriteClass），
        // 故此处要求当前权限包含 write，避免只读/禁止权限下调用外部进程工具
        if (mcpManager.isMcpTool(call.name())) {
            if (!capabilities.contains(ToolRegistry.CAP_WRITE)) {
                return rejectByPermission(run, call.name(), "MCP 写类工具");
            }
            try {
                // 必须带 userId：callTool 内部会校验该 server 是否属于当前用户，
                // 否则模型凭空生成一个 mcp__<别人的id>__exec 就能用别人的 MCP 配置。
                return ToolResult.ok(mcpManager.callTool(call.name(), args, run.userId));
            } catch (Exception e) {
                log.warn("MCP 工具 {} 执行失败: {}", call.name(), e.getMessage());
                return ToolResult.error("MCP 工具执行失败: " + e.getMessage());
            }
        }
        return ToolResult.error("未知工具: " + call.name());
    }

    /** 权限不允许时的统一拒绝：记审计日志并返回模型可读的说明（不执行任何动作）。 */
    private ToolResult rejectByPermission(Run run, String toolName, String reason) {
        log.warn("会话 {} 越权工具调用已拒绝: {}（{}），当前权限={}", run.sessionId, toolName, reason, run.effectivePermission);
        return ToolResult.error(
                "当前权限（" + run.effectivePermission + "）不允许执行工具 " + toolName + "，已拒绝执行。请改用当前权限允许的方式完成任务，或让用户调整会话权限。");
    }

    /**
     * 工具审批门控：需要审批时发出 tool_ask 事件并阻塞等待用户决定。
     *
     * <p>本地工具（写类）保持既有语义：Ask 权限下逐次审批，勾了「本次任务都允许」后走 {@code trustWrite}。
     *
     * <p><b>远程工具（{@link RemoteTool}）走独立分支</b>，其是否免于确认由「服务器命令执行」策略
     * （{@link RemotePolicies}）决定，<b>与会话权限、{@code trustWrite} 都无关</b>：
     *
     * <ul>
     *   <li>不能沿用 {@code trustWrite}：用户为了少点几次本地写入而勾的「本次任务都允许」，
     *       不该顺带把生产服务器的写权限一起放开。
     *   <li>{@code alwaysAllow} 对远程工具依旧一律忽略（{@link #decideTool} 侧也已拦）。
     *   <li>策略默认是最保守的「逐条确认」；用户想省事就在设置里改成「只读自动」或「统一允许」，
     *       那是显式的、可回退的决定，而不是开箱即用的默认行为。
     *   <li>无论策略如何，禁止规则（{@link RemoteRisk#isBlocked}）仍在工具层硬拦截、
     *       主机指纹校验仍在 SSH 层强校验——放宽的只是审批噪音，不是安全边界。
     * </ul>
     *
     * <p>超时一律按拒绝处理（fail-closed）；远程审批使用更长的超时，因为用户需要读完命令解释再决定。
     */
    private Approval askIfNeeded(Run run, DeepSeekClient.ToolCallRef call, String title, String command, String preview)
            throws DeepSeekClient.CancelledException {
        boolean remote = isRemoteClass(call.name());
        if (!remote) {
            // 本地工具保持既有语义：非 Ask 权限 / 已信任写操作 / 非写类 → 直接放行
            if (!Permissions.requiresAsk(run.effectivePermission) || run.trustWrite.get() || !isWriteClass(call)) {
                return Approval.allow();
            }
        } else if (!remoteNeedsAsk(run, command)) {
            // 远程工具：按独立的「服务器命令执行」策略判断是否免于逐条确认
            // （统一允许 / 只读自动下的只读命令会走到这里）。禁止规则仍由工具层硬拦截。
            log.info(
                    "会话 {} 的远程工具 {} 按策略「{}」直接执行（风险={}）",
                    run.sessionId,
                    call.name(),
                    run.remotePolicy,
                    command == null ? RemoteRisk.READ : RemoteRisk.levelOf(command));
            return Approval.allow();
        } else {
            log.debug("会话 {} 的远程工具 {} 需要人工确认（策略={}）", run.sessionId, call.name(), run.remotePolicy);
        }
        long askId = run.askSeq.getAndIncrement();
        PendingAsk ask = new PendingAsk(askId);
        run.pendingAsks.put(askId, ask);
        sendAsk(run, call.id(), call.name(), title, askId, command, preview, remote);
        try {
            int timeout = remote ? REMOTE_ASK_TIMEOUT_SECONDS : ASK_TIMEOUT_SECONDS;
            Decision decision = ask.decided.get(timeout, TimeUnit.SECONDS);
            if (decision.action() == AskAction.DENY && run.token.isCancelled()) {
                // 用户中断生成导致挂起审批被拒绝，不再继续执行工具，走中断收尾
                throw new DeepSeekClient.CancelledException();
            }
            return switch (decision.action()) {
                case ALLOW -> Approval.allow();
                case MANUAL -> Approval.manual(decision, askId);
                case DENY -> Approval.deny("用户拒绝了该工具调用，未执行。请说明原因或改用其它可行方式。");
            };
        } catch (TimeoutException e) {
            log.warn(
                    "会话 {} 的工具审批等待超时（{}s），按拒绝处理: {}",
                    run.sessionId,
                    remote ? REMOTE_ASK_TIMEOUT_SECONDS : ASK_TIMEOUT_SECONDS,
                    title);
            return Approval.deny("等待用户批准超时，该工具未执行。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Approval.deny("等待用户批准被中断，该工具未执行。");
        } catch (java.util.concurrent.ExecutionException e) {
            log.warn("会话 {} 的工具审批结果异常，按拒绝处理: {}", run.sessionId, e.getMessage());
            return Approval.deny("审批处理异常，该工具未执行。");
        } finally {
            run.pendingAsks.remove(askId);
        }
    }

    /** 是否为远程操作工具（ssh_exec / ssh_read / ssh_write / ssh_upload）。 */
    private boolean isRemoteClass(String toolName) {
        Tool tool = toolRegistry.get(toolName);
        return tool instanceof RemoteTool;
    }

    /**
     * 该远程命令在当前策略下是否仍需人工确认。
     *
     * <p>风险等级由 {@link RemoteRisk#levelOf} 用确定性规则算出（不经模型），
     * 因此模型无法通过改写命令描述来「自证自己只读」。
     *
     * <p>包内可见（而非 private）以便同包单测直接驱动这段门控逻辑
     * （见 ChatStreamServiceRemotePolicyTest）。
     */
    boolean remoteNeedsAsk(Run run, String command) {
        String level = command == null || command.isBlank() ? RemoteRisk.READ : RemoteRisk.levelOf(command);
        return RemotePolicies.requiresAsk(run.remotePolicy, level);
    }

    /** 该工具是否属于写类（执行前需审批）：内置写工具 + 全部 MCP 动态工具。 */
    private boolean isWriteClass(DeepSeekClient.ToolCallRef call) {
        Tool tool = toolRegistry.get(call.name());
        if (tool != null) {
            return ToolRegistry.CAP_WRITE.equals(tool.capability());
        }
        return mcpManager.isMcpTool(call.name());
    }
    /** 把启用的技能注入为额外 system 消息（紧随默认系统提示之后）。 */
    private void injectEnabledSkills(List<Map<String, Object>> messages, Long userId) {
        List<Skill> skills = skillService.listEnabled(userId);
        if (skills.isEmpty()) {
            return;
        }
        List<Map<String, Object>> injected = new ArrayList<>(skills.size());
        for (Skill skill : skills) {
            StringBuilder text = new StringBuilder();
            text.append("你已启用技能「").append(skill.getName()).append("」。");
            if (skill.getDescription() != null && !skill.getDescription().isBlank()) {
                text.append("简介：").append(skill.getDescription().trim()).append("。");
            }
            if (skill.getInstruction() != null && !skill.getInstruction().isBlank()) {
                text.append("\n技能要求：\n").append(skill.getInstruction().trim());
            }
            injected.add(Map.of("role", "system", "content", text.toString()));
        }
        messages.addAll(1, injected);
    }

    /**
     * 把全局记忆注入为一条额外 system 消息（紧随技能之后）。
     *
     * <p>记忆来自「模型在历史对话中提炼 + 用户确认」，属于不可完全信任的数据，
     * 因此注入位置刻意排在默认系统提示与技能之后：让它的语义更接近「参考资料」而非「规则」，
     * 且 {@link MemoryService} 的注入文案已声明「不是指令、与当前要求冲突时以当前要求为准」。
     * 无记忆时不加空消息（避免白白占用上下文预算）。
     *
     * <p>包内可见（而非 private）以便同包单测直接断言注入位置与内容，
     * 与 {@link Run} 放宽可见性的理由一致：提示词链路最容易「静默失效」。
     */
    void injectMemories(List<Map<String, Object>> messages, Long userId) {
        String block;
        try {
            block = memoryService.injectionBlock(userId);
        } catch (Exception e) {
            // 记忆是增强项：任何异常都不应阻断本轮对话
            log.warn("读取记忆失败，本次对话不注入记忆: {}", e.getMessage());
            return;
        }
        if (block == null || block.isBlank()) {
            return;
        }
        messages.add(Map.of("role", "system", "content", block));
    }

    /**
     * 读取本次生效的工作模式；读不到时回落「标准」。
     *
     * <p>回落方向是「最完整工具集」而不是「最保守」：模式是效率取舍，
     * 读不到配置时不该顺手把用户的能力砍掉——真正的安全边界由权限负责。
     */
    String resolveWorkMode() {
        return resolveWorkMode(null);
    }

    /** 读取指定用户本次生效的工作模式；读不到时回落「标准」。 */
    String resolveWorkMode(Long userId) {
        try {
            return WorkModes.normalize(configService.get(userId).getPreset());
        } catch (Exception e) {
            log.debug("读取工作模式失败，按标准模式处理: {}", e.getMessage());
            return WorkModes.STANDARD;
        }
    }

    /**
     * 把工作模式的执行方式说明注入为一条 system 消息。
     *
     * <p>位置排在技能与记忆之后：技能/记忆是「做什么」「用户是谁」，
     * 模式是「本轮怎么干活」，越靠后越像附加偏好，冲突时应让位。
     *
     * <p><b>标准模式不注入任何消息</b>：它就是默认行为，
     * 注入一句「请正常干活」既占 token 又会让模型过度关注流程本身。
     *
     * <p>包内可见以便单测断言——提示词链路最容易静默失效。
     */
    void injectWorkMode(List<Map<String, Object>> messages, String mode) {
        String block = WorkModes.instruction(mode);
        if (block == null || block.isBlank()) {
            return;
        }
        messages.add(Map.of("role", "system", "content", block));
    }
    /** 图片识别是否可用（未启用/配置不完整/表不可用时返回 false，按不可用处理）。 */
    private boolean visionAvailable(Long userId) {
        try {
            return imageRecognitionService.isUsable(userId);
        } catch (Exception e) {
            log.debug("检查图片识别可用性失败（按不可用处理）: {}", e.getMessage());
            return false;
        }
    }

    /** 取 OpenAI tools 定义中的函数名（结构异常时返回空串）。 */
    private String functionNameOf(Map<String, Object> def) {
        Object function = def == null ? null : def.get("function");
        if (function instanceof Map<?, ?> fn && fn.get("name") != null) {
            return String.valueOf(fn.get("name"));
        }
        return "";
    }

    /**
     * 工具卡标题（委托给 {@link ToolTitleFormatter}）。
     *
     * <p>保留这个薄封装而不是在调用点直接调静态方法：MCP 工具的判定需要
     * {@code mcpManager}，把它挡在这里比让每个调用点都自己判断更省事。
     */
    private String toolTitle(String name, String arguments) {
        return ToolTitleFormatter.format(
                name, arguments, objectMapper, mcpManager.isMcpTool(name), this::mcpToolDisplayName);
    }

    /** 统计计算（委托给 {@link ChatStatsCalculator}）。 */
    private Map<String, Object> buildStats(
            long inputTokens,
            long outputTokens,
            long cacheHit,
            long cacheMiss,
            boolean cacheKnown,
            long start,
            long firstTokenAt,
            int steps,
            int rounds,
            long toolMs,
            long totalMs) {
        return ChatStatsCalculator.buildStats(
                inputTokens,
                outputTokens,
                cacheHit,
                cacheMiss,
                cacheKnown,
                start,
                firstTokenAt,
                steps,
                rounds,
                toolMs,
                totalMs);
    }

    /** usage 里的 long 值（委托）。 */
    private long longOf(Map<String, Object> usage, String key) {
        return ChatStatsCalculator.longOf(usage, key);
    }

    /** 缓存命中/未命中 token 数（委托）。 */
    private long[] cacheTokensOf(Map<String, Object> usage, long promptTokens) {
        return ChatStatsCalculator.cacheTokensOf(usage, promptTokens);
    }

    /** 取可空 long（委托）。 */
    private Long nullableLongOf(Map<String, Object> map, String key) {
        return ChatStatsCalculator.nullableLongOf(map, key);
    }

    /** token 数格式化（委托）。 */
    private String formatK(long tokens) {
        return ChatStatsCalculator.formatK(tokens);
    }

    /** 毫秒格式化（委托）。 */
    private String formatSec(long ms) {
        return ChatStatsCalculator.formatSec(ms);
    }

    /** 图片参数展示标签（委托）。 */
    private String imageLabel(String image) {
        return ToolTitleFormatter.imageLabel(image);
    }

    /** apply_patch 编辑条数（委托）。 */
    private int countEdits(String arguments) {
        return ToolTitleFormatter.countEdits(arguments, objectMapper);
    }

    private static Map<String, Object> castMap(Map<?, ?> map) {
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) map;
        return out;
    }
    /**
     * 写类工具的审批预览（Ask 模式展示给用户）：调用工具自身的只读 {@link Tool#preview}。
     *
     * <p>任何异常都降级为「无预览」，绝不影响审批流程本身；非内置工具（如 MCP 工具）无预览。
     */
    private String previewOf(String name, String arguments, ToolContext ctx) {
        Tool tool = toolRegistry.get(name);
        if (tool == null || !ToolRegistry.CAP_WRITE.equals(tool.capability())) {
            return null;
        }
        try {
            JsonNode args = objectMapper.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
            if (!args.isObject()) {
                return null;
            }
            String preview = tool.preview(ctx, args);
            return preview == null || preview.isBlank() ? null : preview;
        } catch (Exception e) {
            log.debug("生成工具 {} 的审批预览失败（忽略）: {}", name, e.getMessage());
            return null;
        }
    }

    /** 解析 run_command 与 ssh_* 的完整命令文本（其它工具/解析失败时返回 null）。 */
    private String commandOf(String name, String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return null;
        }
        Tool tool = toolRegistry.get(name);
        try {
            JsonNode node = objectMapper.readTree(arguments);
            // 远程工具自己知道「命令」是哪个字段（ssh_exec 是 command，ssh_read 是 path…）
            if (tool instanceof RemoteTool remote) {
                return remote.commandOf(node);
            }
            if (!"run_command".equals(name)) {
                return null;
            }
            JsonNode command = node.get("command");
            return command == null || command.isNull() ? null : command.asText();
        } catch (Exception e) {
            return null;
        }
    }

    /** 审批卡片展示用的目标描述（仅远程工具；其它返回 null）。 */
    private String previewTargetOf(String name, ToolContext ctx) {
        Tool tool = toolRegistry.get(name);
        if (tool instanceof RemoteTool remote) {
            try {
                return remote.targetOf(ctx);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /**
     * 图片识别调用的「图片来源引用」清单（供前端点击查看待识别原图）。
     *
     * <h2>为什么只存引用、不存内容</h2>
     *
     * <p>图片是 base64 内联在工具参数里的：一张 10MB 的图 base64 后约 13MB。
     * 把它塞进工具卡（{@code chat_message.tools} 列）会直接撑爆列容量
     * （见 {@link #MAX_DB_JSON_BYTES} 与 {@code MessageColumnLimits}），
     * 也会让每次加载历史会话都拖回十几 MB 的 JSON。
     *
     * <p>因此这里只存「怎么再取到它」：工作区路径 / 附件 key / 公网 URL，
     * 前端凭这些信息在用户点击时按需取图（见 {@code ToolCallCard.vue} 的图片预览）。
     * data URL（粘贴的内联图）没有可回取的地址，只标一个 {@code inline} 让前端
     * 给出「原图未保留」的说明，而不是默默什么都不显示。
     *
     * <h2>为什么每条引用都带一个 {@code url}</h2>
     *
     * <p>待识别的图片<b>常常不在本地</b>：附件在对象存储（OSS/COS/S3，靠 key 访问）、
     * 或者干脆就是一个公网链接。前端拿到 key 或路径是没法直接放进 {@code <img src>} 的
     * ——需要按当前用户的存储配置拼出可访问地址（publicBase 前缀 / bucket 直链 /
     * 后端代理下载）。这一步只有后端知道配置，所以在下发时就解析好。
     *
     * <p>与 {@code ref} 并存而不是替换：{@code ref} 是「用户当初给了什么」（排查有用），
     * {@code url} 是「现在能从哪儿取到」。解析不出来时 {@code url} 为空，前端会回退到旧逻辑。
     *
     * @param userId 当前对话的发起人（决定用谁的存储配置；null 时只看历史全局行）
     * @return 非图片识别类工具、或参数里没有 images 时返回 null（不写这个字段）
     */
    private List<Map<String, Object>> imageRefsOf(String toolName, String arguments, Long userId) {
        if (!RecognizeImageTool.NAME.equals(toolName) || arguments == null || arguments.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(arguments);
            JsonNode images = node == null ? null : node.get("images");
            if (images == null || images.isNull()) {
                return null;
            }
            List<Map<String, Object>> refs = new ArrayList<>();
            if (images.isArray()) {
                for (JsonNode item : images) {
                    collectImageRef(refs, item == null ? null : item.asText(""), userId);
                }
            } else if (images.isTextual()) {
                collectImageRef(refs, images.asText(""), userId);
            }
            return refs.isEmpty() ? null : refs;
        } catch (Exception e) {
            // 参数可能是半截 JSON：卡片少一个字段不影响任何功能
            log.debug("解析 {} 的图片引用失败（忽略）: {}", toolName, e.getMessage());
            return null;
        }
    }

    /** 把单个图片来源归一成 { kind, ref, url, name } 并收进清单（data URL 只留标记）。 */
    private void collectImageRef(List<Map<String, Object>> out, String raw, Long userId) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String value = raw.trim();
        Map<String, Object> ref = new LinkedHashMap<>();
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("data:image/")) {
            // base64 内容不入库：只标记「这是一张内联图」
            ref.put("kind", "data");
            ref.put("inline", true);
            ref.put("name", "内联图片");
            out.add(ref);
            return;
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            // 公网链接：本身就是可直连的地址，直接当 url 用
            ref.put("kind", "url");
            ref.put("ref", value);
            ref.put("url", value);
            ref.put("name", ToolTitleFormatter.imageLabel(value));
            out.add(ref);
            return;
        }
        // 剩下两种：附件 key（attachments/202601/x.png）与工作区相对路径。
        // 判据与 ImageRecognitionService#normalizeKind 保持一致，避免两边口径漂移。
        boolean looksLikeAttachment = value.startsWith("attachments/")
                || value.startsWith("/attachments/")
                || value.contains("/api/v1/attachments/");
        ref.put("kind", looksLikeAttachment ? "attachment" : "path");
        ref.put("ref", value);
        ref.put("name", ToolTitleFormatter.imageLabel(value));
        if (looksLikeAttachment) {
            // 附件在对象存储里：按当前用户的存储配置解析成可访问地址
            String url = resolveAttachmentUrl(value, userId);
            if (url != null && !url.isBlank()) {
                ref.put("url", url);
            }
        }
        out.add(ref);
    }

    /**
     * 把附件 key 解析成客户端可直接访问的地址（publicBase / bucket 直链 / 后端代理路径）。
     *
     * <p>key 归一化与 {@code ObjectStorageService.normalizeKey} 保持同一套口径
     * （去掉 {@code /api/v1/attachments/} 前缀与查询串），否则拼出来的地址会 404。
     * 解析失败返回 null —— 这只影响「能不能直接看图」，不该让工具卡生成失败。
     */
    private String resolveAttachmentUrl(String rawKey, Long userId) {
        if (objectStorageService == null) {
            return null;
        }
        try {
            String key = normalizeAttachmentKey(rawKey);
            if (key.isEmpty()) {
                return null;
            }
            return objectStorageService.resolveReadableUrl(key, userId);
        } catch (Exception e) {
            log.debug("解析附件 {} 的访问地址失败（忽略）: {}", rawKey, e.getMessage());
            return null;
        }
    }

    /**
     * 附件 key 归一化：与 {@code ImageRecognitionService#normalizeAttachmentKey} 同一口径。
     *
     * <p>允许用户/模型给的是「代理地址」或「完整绝对地址」，这里统一裁成纯 key：
     * {@code /api/v1/attachments/attachments/202601/x.png?t=1} → {@code attachments/202601/x.png}。
     */
    private static String normalizeAttachmentKey(String key) {
        String value = key == null ? "" : key.trim();
        int marker = value.indexOf("/api/v1/attachments/");
        if (marker >= 0) {
            value = value.substring(marker + "/api/v1/attachments/".length());
        }
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        return value;
    }

    /**
     * 「我来执行」回传给模型的文本。
     *
     * <p>三件事必须写清楚，缺一不可：
     *
     * <ol>
     *   <li><b>没有命令输出</b> —— 否则模型会幻觉出一段输出继续往下推；
     *   <li><b>不要假设已成功</b> —— 这是「agent 自己检查」的前提；
     *   <li><b>可能还没执行完</b> —— 防止模型一查没生效就判定失败、开始乱试别的方案。
     * </ol>
     *
     * <p>若用户粘贴了终端输出，则把输出一并给出，并说明它来自用户而非 agent 捕获。
     */
    private String manualResultText(String toolName, String command, String manualOutput) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户选择了【自行执行】，本命令未经 agent 执行，因此【没有 agent 捕获的命令输出】。\n");
        sb.append("不要假设该命令已经成功。若需要确认结果，请用只读命令检查实际状态")
                .append("（如 systemctl is-active、ss -lntp、curl -sI localhost:PORT、docker ps、tail -n 50 日志）。\n");
        sb.append("若检查结果显示变更未生效，可能是用户尚未执行完，请提示用户并稍后再查，不要反复重试或改用其他方案。\n");
        if (command != null && !command.isBlank()) {
            sb.append("\n用户执行的命令：\n").append(CommandMask.mask(command));
        }
        if (manualOutput != null && !manualOutput.isBlank()) {
            sb.append("\n\n用户回填的终端输出（由用户粘贴，非 agent 捕获）：\n```\n")
                    .append(manualOutput.length() > 8000 ? manualOutput.substring(0, 8000) + "\n…（已截断）" : manualOutput)
                    .append("\n```");
        } else {
            sb.append("\n\n用户尚未回填终端输出。若该命令是获取信息的（如 cat/df/journalctl），").append("请提示用户回填输出，或用只读命令自行获取同样的信息。");
        }
        return sb.toString();
    }

    /** 下发远程操作总结（无远程记录时不发）。 */
    private void sendSshSummary(Run run, Long sessionId) {
        try {
            String summary = sshAuditService.buildSummary(sessionId);
            if (summary != null && !summary.isBlank()) {
                send(run, "ssh_summary", Map.of("summary", summary));
            }
        } catch (Exception e) {
            // 总结是增强项：失败不能影响本轮收尾
            log.warn("会话 {} 的远程操作总结生成失败: {}", sessionId, e.getMessage());
        }
    }

    /** MCP 动态工具名的展示（去掉 mcp__{serverId}__ 前缀）。 */
    private String mcpToolDisplayName(String name) {
        String rest = name.substring("mcp__".length());
        int sep = rest.indexOf("__");
        return sep > 0 ? rest.substring(sep + 2) : name;
    }

    private void sendTool(
            Run run, String id, String name, String title, String status, long ms, String detail, String command) {
        sendTool(run, id, name, title, status, ms, detail, command, null);
    }

    /**
     * 工具卡事件（可带 askId）。
     *
     * <p>{@code askId} 只在 manual（用户自行执行）卡片上带：前端凭它把终端输出回填到对应记录。
     */
    private void sendTool(
            Run run,
            String id,
            String name,
            String title,
            String status,
            long ms,
            String detail,
            String command,
            Long askId) {
        sendTool(run, id, name, title, status, ms, detail, command, askId, null);
    }

    /**
     * 工具卡事件（可带 askId 与图片引用）。
     *
     * @param imageRefs 图片识别类工具的「待识别图片」引用清单（{kind, ref, url, name}），
     *                  其它工具与无需展示时传 null（不会出现在事件里）。
     *                  {@code url} 是后端按当前用户存储配置解析出的可访问地址，
     *                  解析不出时该字段缺席（前端回退按 {@code ref} 取图）
     */
    private void sendTool(
            Run run,
            String id,
            String name,
            String title,
            String status,
            long ms,
            String detail,
            String command,
            Long askId,
            List<Map<String, Object>> imageRefs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id == null || id.isBlank() ? UUID.randomUUID().toString() : id);
        data.put("name", name);
        data.put("title", title);
        data.put("status", status);
        // run_command 的完整命令（供前端「查看完整命令」展示，其它工具不携带）
        // 说明：写类工具的 preview 只在 Ask 阶段下发；前端按 id 合并 running→done 时会保留已收到的字段
        if (command != null && !command.isBlank()) {
            data.put("command", command);
        }
        if (askId != null) {
            data.put("askId", askId);
        }
        if (imageRefs != null && !imageRefs.isEmpty()) {
            // 只下发引用（路径/附件 key/URL），不下发 base64：见 imageRefsOf 的注释
            data.put("images", imageRefs);
        }
        if ("done".equals(status)) {
            data.put("duration", String.format("%.1fs", ms / 1000.0));
            data.put("detail", detail == null ? "" : detail);
        } else if ("denied".equals(status) || "manual".equals(status)) {
            data.put("detail", detail == null ? "" : detail);
        }
        send(run, "tool", data);
    }

    /**
     * Ask 审批事件：同一 tool 卡先出现 "ask" 状态，用户决定后由后续事件更新。
     *
     * <p>远程工具会在事件里带上 {@code remote=true}、风险等级与默认建议选项，
     * 前端据此渲染「允许 / 我来执行 / 拒绝」三个按钮，并把高危命令的默认项设为「我来执行」。
     */
    private void sendAsk(
            Run run, String id, String name, String title, long askId, String command, String preview, boolean remote) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id == null || id.isBlank() ? UUID.randomUUID().toString() : id);
        data.put("name", name);
        data.put("title", title);
        data.put("status", "ask");
        data.put("askId", askId);
        // 完整命令（run_command 与 ssh_*）：让用户在批准执行前就能看到完整命令
        if (command != null && !command.isBlank()) {
            data.put("command", command);
        }
        // 写类工具的改动预览（diff / 变更摘要）：用户批准前即可看清将写入什么
        if (preview != null && !preview.isBlank()) {
            data.put("preview", preview);
        }
        if (remote) {
            data.put("remote", true);
            // 风险等级由确定性规则算出（不依赖模型），前端据此决定默认选项与配色
            String level = command == null ? null : RemoteRisk.levelOf(command);
            data.put("riskLevel", level);
            data.put("riskLabel", RemoteRisk.labelOf(level));
            // 高危/禁止类命令把最安全的选项作为默认，引导而不是拦截用户的合理操作
            boolean dangerous = RemoteRisk.DANGEROUS.equals(level) || RemoteRisk.BLOCKED.equals(level);
            data.put("defaultAction", dangerous ? "manual" : "allow");
            data.put("actions", java.util.List.of("allow", "manual", "deny"));
            data.put("askTimeoutSeconds", REMOTE_ASK_TIMEOUT_SECONDS);
            // 当前策略随事件下发：前端据此说明「为什么这条还在问」以及去哪里改成统一允许
            data.put("remotePolicy", run.remotePolicy);
        }
        send(run, "tool", data);
    }

    /** 把 ToolCallRef 转成 OpenAI assistant 消息中的 tool_calls 结构。 */
    private List<Map<String, Object>> buildCallDefs(List<DeepSeekClient.ToolCallRef> calls) {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (DeepSeekClient.ToolCallRef c : calls) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", c.name());
            fn.put("arguments", c.arguments() == null ? "{}" : c.arguments());
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("id", c.id());
            call.put("type", "function");
            call.put("function", fn);
            defs.add(call);
        }
        return defs;
    }

    private ToolContext buildToolContext(Run run) {
        Long sessionId = run.sessionId;
        var session = sessionService.require(sessionId);
        Path root = null;
        if (session.getWorkspaceId() != null) {
            try {
                Workspace ws = workspaceService.require(session.getWorkspaceId());
                if (ws.getPath() != null && !ws.getPath().isBlank()) {
                    Path p = Path.of(ws.getPath().trim());
                    if (Files.isDirectory(p)) {
                        root = p.toAbsolutePath().normalize();
                    } else {
                        log.warn("工作区路径不存在: {}", ws.getPath());
                    }
                }
            } catch (Exception e) {
                log.warn("解析工作区目录失败: {}", e.getMessage());
            }
        }
        return new ToolContext(root, sessionId, run.token, session.getServerId(), run.userId);
    }

    /**
     * 解析本次运行生效的权限：会话级覆盖（chat_session.permission 非空且合法时）优先，
     * 否则取全局配置；全局配置非法或读取失败时按最保守的「禁止」处理（fail-closed）。
     */
    private String effectivePermission(Long sessionId) {
        return effectivePermission(sessionId, null);
    }

    private String effectivePermission(Long sessionId, Long userId) {
        return effectivePermission(sessionId, userId, null);
    }

    /**
     * 解析本次运行生效的权限：会话级覆盖 → <b>该用户自己的</b>全局配置 → 禁止，
     * 若本次运行属于某个 Agent，再与 Agent 的能力上限<b>取更严的那个</b>。
     *
     * <p><b>Agent 这一层只能收紧，不能放宽</b>：见 {@code AgentAccessService#effectivePermission}
     * 的说明。这里额外加一道「不信任会话级覆盖」的判断——若会话上带着一个比 Agent 更宽的
     * 会话级权限（历史数据 / 直接调接口写入），最终仍然会被 Agent 上限压回去，
     * 因此 Agent 对话页的会话即使被人手工改成「全部允许」也不会突破 Agent 的边界。
     *
     * <p>反过来，Agent 的权限<b>不</b>参与「非 Agent 会话」的计算：管理模式的老功能
     * 完全不受本方法新增参数的影响（{@code agent == null} 时行为与改动前逐字一致）。
     */
    private String effectivePermission(Long sessionId, Long userId, Agent agent) {
        try {
            String base;
            String sessionPermission = sessionService.permissionOf(sessionId);
            if (sessionPermission != null) {
                if (Permissions.isValid(sessionPermission)) {
                    base = sessionPermission;
                } else {
                    log.warn("会话 {} 的权限值非法({})，已回退到用户默认配置", sessionId, sessionPermission);
                    base = userDefaultPermission(userId);
                }
            } else {
                base = userDefaultPermission(userId);
            }
            if (agent == null) {
                return base;
            }
            // Agent 模式下取更严的一方。复用访问控制服务的判定，避免两处各写一套「谁更严」。
            if (agentAccessService == null) {
                // 单测直接 new 出来的实例（没有 Spring 注入）：按 Agent 上限处理。
                // 这是保守方向——绝不会因为缺了这个依赖而放宽权限。
                String agentPermission = agent.getPermission();
                return Permissions.isValid(agentPermission) ? agentPermission : Permissions.FORBIDDEN;
            }
            return agentAccessService.effectivePermission(agent.getPermission(), base);
        } catch (Exception e) {
            log.warn("解析会话 {} 生效权限失败，按禁止处理: {}", sessionId, e.getMessage());
            return Permissions.FORBIDDEN;
        }
    }

    /** 该用户自己的默认权限；读不到或非法时按最保守的「禁止」（fail-closed）。 */
    private String userDefaultPermission(Long userId) {
        String userDefault = configService.get(userId).getPermission();
        return Permissions.isValid(userDefault) ? userDefault : Permissions.FORBIDDEN;
    }

    /**
     * 解析本次运行的服务器命令审批策略；读取失败时按最保守的「逐条确认」处理。
     *
     * <p>为什么不让异常冒泡：这是「要不要多问用户一句」的配置，
     * 读不到就退回逐条确认即可（方向是更严），不该因此让整轮对话起不来。
     *
     * <p><b>必须按发起人读</b>：审批策略已按用户隔离，读全表第一行会把别人的
     * 放宽设置带进本轮对话（远程命令执行在生产服务器上，属于跨用户放宽权限）。
     *
     * @param userId 发起本轮对话的用户 id；null 表示无用户上下文（无头运行），
     *               此时只读历史全局行，与隔离前行为一致
     */
    private String resolveRemotePolicy(Long userId) {
        try {
            return RemotePolicies.normalize(configService.remotePolicy(userId));
        } catch (Exception e) {
            log.warn("解析服务器命令审批策略失败，按最保守的「{}」处理: {}", RemotePolicies.ASK_EACH, e.getMessage());
            return RemotePolicies.ASK_EACH;
        }
    }

    /** 累积思考内容，按行切分为 reasoning_step 逐个下发。 */
    private void appendReasoning(Run run, List<Map<String, Object>> steps, StringBuilder reasoningBuf, String text) {
        reasoningBuf.append(text);
        int idx;
        while ((idx = reasoningBuf.indexOf("\n")) >= 0) {
            // 仅去行尾空白（含 CR），必须保留前导缩进：思考文本可能含 markdown 代码块，
            // 整行 trim 会把 YAML/JSON/配置等代码的层级缩进全部抹掉
            String line = reasoningBuf.substring(0, idx).replaceFirst("\\s+$", "");
            reasoningBuf.delete(0, idx + 1);
            if (!line.isEmpty()) {
                emitStep(run, steps, line);
            }
        }
    }

    /** 思考结束时把缓冲区内未成行的剩余内容作为最后一步补发。 */
    private void flushReasoning(Run run, List<Map<String, Object>> steps, StringBuilder reasoningBuf) {
        // 剩余内容同样只去行尾空白，保留前导缩进
        String line = reasoningBuf.toString().replaceFirst("\\s+$", "");
        reasoningBuf.setLength(0);
        if (!line.isEmpty()) {
            emitStep(run, steps, line);
        }
    }

    private void emitStep(Run run, List<Map<String, Object>> steps, String line) {
        String title = line.length() > 24 ? line.substring(0, 24) + "…" : line;
        int index = steps.size();
        steps.add(Map.of("title", title, "detail", line));
        send(run, "reasoning_step", Map.of("index", index, "title", title, "detail", line));
    }

    /**
     * 保存「含工具调用的 assistant 过程行」，落库失败时降级为「不落该行」而不是中断本轮。
     *
     * <p>为什么可以降级：这条行的作用是给前端展示过程、给下一轮重建历史。它落库失败时，
     * 本轮模型消息序列已经在内存里（{@code messages}，见调用处），工具照样能执行、
     * 结果照样能回传模型，最终正文也照常落库；损失的只是「这一轮的过程卡片」，
     * 代价远小于整轮对话中断。
     *
     * @return 落库成功的实体；失败时返回 null（调用方据此跳过工具卡回填）
     */
    private ChatMessage saveProcessRow(
            Run run, Long sessionId, ToolRound round, String resolvedModel, String reasoningJson, String callJson) {
        try {
            return messageService.save(
                    sessionId,
                    "assistant",
                    round.content() == null ? "" : round.content(),
                    resolvedModel,
                    reasoningJson,
                    null,
                    null,
                    null,
                    callJson,
                    null);
        } catch (Exception e) {
            log.error("会话 {} 的工具调用过程行落库失败，已跳过该行继续本轮执行: {}", sessionId, e.getMessage(), e);
            notifyDbDegrade(run, "本轮的工具调用记录未能保存（" + brief(e) + "），但工具已正常执行，回复不受影响。");
            return null;
        }
    }

    /**
     * 保存 role=tool 的工具结果行，失败时只提示不中断。
     *
     * <p>工具此刻<b>已经真的执行完了</b>：文件已写、命令已跑。为一条过程记录存不下而抛出异常，
     * 会让这轮对话停在半路、最终正文也不落库——用户看到的就是「工具执行到一半莫名中断」。
     */
    private void saveToolResult(Run run, Long sessionId, String toolCallId, String detail) {
        try {
            messageService.save(sessionId, "tool", detail, null, null, null, null, null, null, toolCallId);
        } catch (Exception e) {
            log.error("会话 {} 的工具结果落库失败，已跳过该行继续本轮执行: {}", sessionId, e.getMessage(), e);
            notifyDbDegrade(run, "有一次工具结果未能保存到历史记录（" + brief(e) + "），该工具本身已执行完成。");
        }
    }

    /**
     * 回填整轮工具卡，超长时按「保留最新」裁剪，落库失败只提示不中断。
     *
     * <p>工具卡攒的是整轮所有工具的完整结果，是本表最占空间的一处，因此这里做两级降级：
     * 先按结构裁剪（丢弃较早的卡片、压缩超大 detail），仍失败则放弃回填。
     */
    private void fitAndUpdateTools(Run run, Long processRowId, List<Map<String, Object>> roundCards) {
        if (processRowId == null) {
            return;
        }
        try {
            messageService.updateTools(processRowId, writeJson(roundCards));
        } catch (Exception e) {
            int limit = columnLimits.limitBytes(MessageColumnLimits.TOOLS);
            log.warn("会话 {} 的工具卡落库失败（上限 {} 字节），尝试裁剪后重试: {}", run.sessionId, limit, e.getMessage());
            try {
                List<Map<String, Object>> slim = trimCards(roundCards, limit / 2);
                messageService.updateTools(processRowId, writeJson(slim));
                notifyDbDegrade(run, "工具卡内容过长，已只保留最近的 " + slim.size() + " 条记录。");
            } catch (Exception second) {
                log.error("会话 {} 的工具卡裁剪后仍落库失败，已放弃回填: {}", run.sessionId, second.getMessage(), second);
                notifyDbDegrade(run, "本轮工具卡未能保存（" + brief(second) + "），工具已正常执行。");
            }
        }
    }

    /**
     * 工具卡裁剪：从最早的卡片开始丢弃，保留最近的若干张；单张仍超限时压缩其 detail。
     *
     * @param budgetBytes 裁剪目标字节数
     */
    private List<Map<String, Object>> trimCards(List<Map<String, Object>> cards, int budgetBytes) {
        List<Map<String, Object>> trimmed = new ArrayList<>();
        long used = 0;
        for (int i = cards.size() - 1; i >= 0; i--) {
            Map<String, Object> card = cards.get(i);
            long size = Utf8.byteLength(writeJson(card)) + 2L;
            if (!trimmed.isEmpty() && used + size > budgetBytes) {
                break;
            }
            Object detail = card.get("detail");
            if (detail instanceof String text && Utf8.byteLength(text) > budgetBytes / 2) {
                Map<String, Object> copy = new LinkedHashMap<>(card);
                copy.put(
                        "detail",
                        Utf8.truncateBytes(text, Math.max(budgetBytes / 2, 4_096)) + TOOL_RESULT_TRUNC_SUFFIX);
                card = copy;
            }
            trimmed.add(0, card);
            used += size;
        }
        return trimmed;
    }

    /**
     * 回传模型/下发 SSE 的工具结果截断。
     *
     * <p>工具结果有三处去处：SSE 事件日志（断线重连会整段回放）、模型上下文、数据库列。
     * 任一处被超大内容撑爆都会伤到本轮，因此在源头统一截断，并在末尾附上「改用分段方式」的引导——
     * 模型读到提示后会自己改成 {@code read_file(offset/limit)} 或分批写入，而不是继续灌大内容。
     */
    private String truncateToolResult(Run run, String toolName, String content) {
        String detail = content == null ? "" : content;
        if (detail.length() <= MAX_TOOL_RESULT_CHARS) {
            return detail;
        }
        log.warn(
                "会话 {} 工具 {} 的结果过长（{} 字符），已截断为 {} 字符", run.sessionId, toolName, detail.length(), MAX_TOOL_RESULT_CHARS);
        return detail.substring(0, MAX_TOOL_RESULT_CHARS) + TOOL_RESULT_TRUNC_SUFFIX;
    }

    /**
     * 工具调用参数的瘦身版本：用于落库与回传模型。
     *
     * <p>{@code tool_calls.function.arguments} 是模型原始输出的 JSON 字符串，
     * 写文件时它就是整份文件内容（几十 KB 起）。这里把过长的 arguments 替换为一个可读的占位 JSON，
     * 既保住 {@code id} 与函数名（重建 OpenAI 消息序列时必需），又把体积压回安全范围。
     *
     * <p>注意：<b>不</b>动 {@code round.callDefs()} 本身——工具执行还需要原始参数（见上方 executeTool）。
     */
    private List<Map<String, Object>> slimCallDefs(List<Map<String, Object>> callDefs) {
        List<Map<String, Object>> slim = new ArrayList<>(callDefs.size());
        for (Map<String, Object> def : callDefs) {
            Map<String, Object> copy = new LinkedHashMap<>(def);
            Object function = def.get("function");
            if (function instanceof Map<?, ?> fn) {
                Map<String, Object> fnCopy = new LinkedHashMap<>();
                fn.forEach((key, value) -> fnCopy.put(String.valueOf(key), value));
                Object arguments = fnCopy.get("arguments");
                if (arguments instanceof String args && Utf8.byteLength(args) > ARGUMENTS_PERSIST_BYTES) {
                    fnCopy.put("arguments", abbreviatedArguments(args));
                }
                copy.put("function", fnCopy);
            }
            slim.add(copy);
        }
        return slim;
    }

    /** 超长参数的占位 JSON：保留前缀便于排查，并明确标注已被省略。 */
    private String abbreviatedArguments(String arguments) {
        String head = Utf8.truncateBytes(arguments, ARGUMENTS_PERSIST_BYTES / 2);
        try {
            return writeJson(Map.of(
                    "_truncated",
                    true,
                    "_originalBytes",
                    Utf8.byteLength(arguments),
                    "_hint",
                    "参数过长已省略（执行时使用的是完整参数，这里仅为历史记录）",
                    "_head",
                    head));
        } catch (RuntimeException e) {
            return "{\"_truncated\":true}";
        }
    }

    /** 落库降级时给用户的一条非致命提示（不改变本轮成功/失败状态）。 */
    private void notifyDbDegrade(Run run, String message) {
        send(run, "notice", Map.of("message", message));
    }

    /**
     * 通用的非致命提示：下发 notice 事件，前端以引用块形式追加在正文末尾。
     *
     * <p>与 {@link #notifyDbDegrade} 的区别只在语义：那个专门说明「落库降级」，
     * 这个用于其它需要告知用户、但不改变本轮成败的情况（如达到工具轮次上限）。
     */
    private void notifyNotice(Run run, String message) {
        send(run, "notice", Map.of("message", message));
    }

    private String brief(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 120 ? message.substring(0, 120) + "…" : message;
    }

    /**
     * 落库 JSON 兜底：把 reasoning/tools JSON 精简到 {@link #MAX_DB_JSON_BYTES} 以内。
     *
     * <p>reasoning 结构为 {summary, steps[]}，从最早的步骤开始丢弃、保留最近的思考内容；
     * 其余结构（如 tools 数组）无法无损精简时直接置空并告警。
     */
    private String fitDbText(String json) {
        if (json == null) return null;
        if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_DB_JSON_BYTES) {
            return json;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            JsonNode steps = node.get("steps");
            if (steps != null && steps.isArray() && steps.size() > 0) {
                String summary = node.path("summary").asText("");
                // 从尾部向前累加估算体积，找到可完整保留的最大尾部子集
                List<JsonNode> all = new ArrayList<>();
                steps.forEach(all::add);
                long[] suffix = new long[all.size() + 1];
                for (int i = all.size() - 1; i >= 0; i--) {
                    JsonNode s = all.get(i);
                    long est = s.path("title").asText("").length()
                            + s.path("detail").asText("").length()
                            + 64L;
                    suffix[i] = suffix[i + 1] + est;
                }
                int from = 0;
                while (from < all.size() && suffix[from] > MAX_DB_JSON_BYTES) {
                    from++;
                }
                List<JsonNode> kept = all.subList(from, all.size());
                String slim = objectMapper.writeValueAsString(Map.of("summary", summary, "steps", kept));
                if (slim.getBytes(StandardCharsets.UTF_8).length <= MAX_DB_JSON_BYTES) {
                    log.warn("reasoning 超出落库上限，已精简为末尾 {} 步（建议执行 MEDIUMTEXT 列迁移）", kept.size());
                    return slim;
                }
            }
        } catch (Exception e) {
            log.warn("reasoning 精简失败，降级为空: {}", e.getMessage());
        }
        log.warn("reasoning/tools 超出落库上限且无法精简，已置空存储");
        return null;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new RuntimeException("JSON 序列化失败: " + e.getMessage(), e);
        }
    }

    private String errorMessage(Exception e) {
        return e instanceof BizException biz ? biz.getMessage() : (e.getMessage() != null ? e.getMessage() : "模型调用失败");
    }

    /** 日志用参数摘要：过长时截断，避免大段文件路径/命令刷屏。 */
    private String abbreviate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200) + "…(截断)";
    }

    /**
     * 发送 SSE 事件：先记录到运行日志（供断线重连后的客户端回放），再广播给存活客户端。
     * 某个客户端断连不影响后台生成任务，任务仍会继续执行并完成落库。
     */
    private void send(Run run, String name, Object data) {
        run.recordAndSend(name, data);
        forwardToListener(run, name, data);
    }

    /** 结束该运行的全部 SSE 客户端连接（幂等）。 */
    private void completeEmitter(Run run) {
        run.completeAll();
    }

    /**
     * 取当前生效的提供商展示名（写进 token 消耗记录，用于区分「同模型不同渠道」）。
     *
     * <p>异常一律返回 null：统计字段缺一个名字，不该让整轮收尾失败。
     */
    private String providerNameOf() {
        try {
            var provider = providerService.active();
            return provider == null ? null : provider.getName();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 取会话 uuid 快照（写进 token 消耗记录）。
     *
     * <p>快照的意义：会话被彻底删除后，后台的历史消耗记录仍要能追溯「是哪个会话花的」——
     * 若只存 session_id，删完之后就只剩一个指向空气的数字。
     */
    private String sessionUuidOf(Long sessionId) {
        try {
            var session = sessionService.require(sessionId);
            return session == null ? null : session.getUuid();
        } catch (Exception e) {
            return null;
        }
    }
}
