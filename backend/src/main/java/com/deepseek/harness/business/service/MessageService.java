package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.MessageColumnLimits;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.pojo.vo.PageVO;
import com.deepseek.harness.business.tool.BuiltinWorkflows;
import com.deepseek.harness.common.DbRetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 消息服务。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MessageService {

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** 模型调用时注入的系统提示。 */
    private static final String SYSTEM_PROMPT =
            "你是 DeepSeek Harness 的编程助手，擅长解答编程问题、分析代码与给出可执行方案。" + "回答使用中文，条理清晰，必要时给出代码示例与 markdown 结构。";

    /**
     * 大内容写入约定：随系统提示注入，约束模型不要在一次工具调用里塞入超长内容。
     *
     * <p>为什么必须写进提示：单次调用塞入几十 KB 内容会同时推高「模型输出长度、工具调用记录落库体积、
     * SSE 事件体积」三处开销，任一超限都会让这一轮变得脆弱（历史上表现为工具调用中途中断）。
     * 工具侧已做了截断与分段提示等兜底（见 WriteFileTool），但让模型从源头上就分批写，
     * 比事后截断更省 token、也不丢内容。
     */
    private static final String LARGE_CONTENT_PROMPT = "写大文件时请分段写入：先用 write_file 写入第一段，之后用 write_file(append=true) 逐段追加"
            + "（单次 content 建议不超过 32KB）。不要在一次工具调用里塞入整份大文件内容——"
            + "单次内容过长会导致调用失败或本轮中断。"
            + "读取大文件时同样分段：用 read_file 的 offset/limit 分批读，不要一次读整个大文件。";

    /**
     * 系统提示中紧随其后的「内置能力清单」，内容由 {@link BuiltinWorkflows} 统一维护。
     *
     * <p>刻意只讲「有哪些能力、什么时候该用」而不展开执行细节：细节由 {@code builtin_workflow}
     * 工具按需加载，避免常驻内容挤占上下文预算；同时让「非必要不触发」这条约束每次对话都被重申。
     */
    private static final String BUILTIN_PROMPT = BuiltinWorkflows.systemPromptBlock();

    /**
     * 发送给模型的历史内容 token 估算预算（2 字符 ≈ 1 token）。
     *
     * <p>按当前生效模型的上下文窗口自适应（见 ProviderService#historyBudgetTokens），
     * 预留出系统提示/技能指令/工具定义与输出的空间；超过预算时按「优先保留最新」丢弃更早的历史。
     */
    private static final int MAX_MSG_CHARS = 50_000;

    private static final String TRUNC_SUFFIX = "\n…（内容过长，已截断）";

    /**
     * 上下文压缩点：role=summary 的消息既标记压缩位置，也承载压缩摘要正文。
     *
     * <p>该消息之后（含自身）的消息才是模型当前上下文；更早的原文仍保留在记录中供用户回看，
     * 但不再发给模型（见 {@link #buildLlmMessages}）。
     */
    public static final String ROLE_SUMMARY = "summary";

    /** 压缩摘要注入模型上下文时的引导语。 */
    private static final String SUMMARY_PREFIX = "以下是此前对话的压缩摘要（更早的原文已不在上下文中，若摘要信息不足请向用户确认）：\n";

    private final MessageMapper messageMapper;
    private final ObjectMapper objectMapper;
    private final ProviderService providerService;
    private final MessageColumnLimits columnLimits;
    private final SessionService sessionService;
    private final RemoteServerService remoteServerService;

    /** 落库重试次数与首次退避毫秒数：只针对瞬时故障（死锁/连接重置），确定性故障立即降级。 */
    private static final int DB_RETRY_ATTEMPTS = 3;

    private static final long DB_RETRY_BASE_DELAY_MS = 120L;

    /**
     * 会话消息列表（按发送顺序）。过程式展示下除 user / 最终 assistant 外，
     * 还会返回「携带工具调用的 assistant 过程行」（其中的播报文字/思考/工具卡按轮次落库）。
     * 仅 tool 结果行与「纯工具调用且无任何可见内容」的中间行不返回；压缩点（role=summary）一并返回，
     * 供前端以「上下文已压缩」卡片展示摘要。
     */
    public List<MessageVO> listBySession(Long sessionId) {
        return messageMapper
                .selectList(new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .and(w -> w.eq(ChatMessage::getRole, "user")
                                .or()
                                .eq(ChatMessage::getRole, "assistant")
                                .or()
                                .eq(ChatMessage::getRole, ROLE_SUMMARY))
                        .orderByAsc(ChatMessage::getId))
                .stream()
                .filter(this::isDisplayable)
                .map(this::toVO)
                .toList();
    }

    /**
     * 会话里全部「用户提问」的轻量锚点列表（供右侧提问导航用）。
     *
     * <p>为什么需要单独一个接口：消息正文改成游标分页后，前端首屏只有最近一页，
     * 而右侧提问导航是「整个会话的提问地图」——只按已加载的消息生成，
     * 长会话就只会显示最后几条提问，用户根本翻不到前面问过什么。
     *
     * <p>只回 id / 首行摘要 / 时间，<b>不查 content 全文以外的字段</b>：
     * 提问数再多也就是几十上百条短文本，比为了导航去加载全部消息便宜得多。
     *
     * @return 按 id 升序（即提问的时间顺序）排列的锚点
     */
    public List<Map<String, Object>> questionAnchors(Long sessionId) {
        List<ChatMessage> rows = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .select(ChatMessage::getId, ChatMessage::getContent, ChatMessage::getCreatedAt)
                .eq(ChatMessage::getSessionId, sessionId)
                .eq(ChatMessage::getRole, "user")
                .orderByAsc(ChatMessage::getId));
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        int index = 0;
        for (ChatMessage row : rows) {
            // SQL 已按 role=user 过滤，这里再判一次：导航序号是「第几问」的展示依据，
            // 一旦有非 user 行混进来，后面所有序号都会错位。
            if (!"user".equals(row.getRole())) {
                continue;
            }
            String text = row.getContent() == null ? "" : row.getContent().trim();
            if (text.isEmpty()) {
                continue;
            }
            index++;
            String firstLine = text.lines().findFirst().orElse(text).trim();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getId());
            item.put("index", index);
            item.put("label", firstLine.length() > 40 ? firstLine.substring(0, 40) + "…" : firstLine);
            item.put("excerpt", text.length() > 120 ? text.substring(0, 120) + "…" : text);
            item.put("time", timeOf(row.getCreatedAt()));
            out.add(item);
        }
        return out;
    }

    /** 提问导航里的时间文案（HH:mm；无时间时返回空串）。 */
    private String timeOf(LocalDateTime time) {
        return time == null ? "" : time.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    /**
     * 分页读取会话消息（游标分页，从最新往更早翻）。
     *
     * <p>为什么不一次性全量返回：一轮工具密集的对话能产生几十条过程行，几十轮之后单次响应
     * 就是几 MB，用户点开老会话要等好几秒、切回来又要再等一次。这里只取「最近 N 条」，
     * 用户往上游到时再取更早的一页。
     *
     * <p><b>游标用 id 而不是 offset</b>：生成过程中新消息会不断追加，用 offset 翻页会让
     * 第 2 页与第 1 页出现重叠或跳空；id 是单调递增的，{@code beforeId} 永远是稳定的边界。
     *
     * <p>展示过滤（{@link #isDisplayable}）发生在取数之后，因此这里多取一些再截断：
     * 否则被过滤掉的过程行会占掉配额，导致某一页「看起来只返回了几条」。
     *
     * @param sessionId 会话 id
     * @param beforeId 只取 id 小于它的消息；null 表示从最新开始
     * @param limit 期望返回的展示条数（1..200）
     * @return 按 id 升序排列的一页消息
     */
    public PageVO<MessageVO> pageBySession(Long sessionId, Long beforeId, int limit) {
        int want = Math.min(Math.max(limit, 1), 200);
        // 多取一些以抵消展示过滤造成的损耗（过程行占比较高时也不至于一页只剩两三条）
        int fetch = Math.min(want * 3, 600);
        // LIMIT 只能拼字符串（MyBatis-Plus 的 last 不支持占位符），入参已强制为 int，无注入面
        List<ChatMessage> rows = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .lt(beforeId != null, ChatMessage::getId, beforeId)
                .and(w -> w.eq(ChatMessage::getRole, "user")
                        .or()
                        .eq(ChatMessage::getRole, "assistant")
                        .or()
                        .eq(ChatMessage::getRole, ROLE_SUMMARY))
                .orderByDesc(ChatMessage::getId)
                .last("LIMIT " + fetch));
        List<ChatMessage> displayable =
                rows.stream().filter(this::isDisplayable).toList();
        // 还有没有更多，取决于「原始行」是否取满：若 displayable 不足一页但原始行取满了，
        // 说明后面还有被过滤掉的过程行，仍然需要继续往前翻，否则用户会卡在「加载更早」点不动。
        boolean hasMore = rows.size() >= fetch || displayable.size() > want;
        List<ChatMessage> page = displayable.subList(0, Math.min(want, displayable.size()));
        // 结果集是倒序取的，对外统一升序（前端按时间正序渲染）
        List<MessageVO> items = new ArrayList<>();
        for (ChatMessage row : page) {
            items.add(toVO(row));
        }
        java.util.Collections.reverse(items);
        // 游标取本页实际返回的最早一条；本页为空（整页都是过程行）时退回本批原始行的最早一条，
        // 保证下一次还能继续往前翻，而不是拿到 null 就再也点不动。
        Long nextBefore;
        if (!page.isEmpty()) {
            nextBefore = page.get(page.size() - 1).getId();
        } else if (!rows.isEmpty()) {
            nextBefore = rows.get(rows.size() - 1).getId();
        } else {
            hasMore = false;
            nextBefore = null;
        }
        return new PageVO<>(items, hasMore, nextBefore);
    }

    /**
     * 该行是否应展示给用户：user 与最终 assistant（无 tool_calls）始终展示；
     * 含 tool_calls 的过程行仅在带有正文播报 / 思考 / 工具卡时才展示，
     * 纯中间调用（空内容、无思考、无工具卡）不占位。
     */
    private boolean isDisplayable(ChatMessage message) {
        if (!"assistant".equals(message.getRole())) {
            return true;
        }
        if (isBlank(message.getToolCalls())) {
            return true;
        }
        return !isBlank(message.getContent()) || !isBlank(message.getReasoning()) || !isBlank(message.getTools());
    }

    /**
     * 保存一条消息并返回回填主键后的实体。
     *
     * <p>落库前会把各字段截断到「列的真实容量」内（见 {@link MessageColumnLimits}），
     * 并对瞬时故障退避重试。这两件事放在这里而不是调用方，是因为 save 是消息落库的唯一入口：
     * 只要有一个调用点漏做兜底，超长字段就会让 insert 整条失败，
     * 异常一路冒泡打断工具调用循环，用户看到的就是「工具调用好好的突然中断」。
     *
     * <p>工具卡与工具结果超限时按「保留最新」裁剪：对模型而言，最近的工具轮次最有价值；
     * 对用户而言，过程记录少一条远好过整轮对话崩掉。
     *
     * @param toolCalls 含工具调用的 assistant 消息的 OpenAI tool_calls JSON（其余角色传 null）
     * @param toolCallId role=tool 时关联的 tool_call id（其余角色传 null）
     */
    public ChatMessage save(
            Long sessionId,
            String role,
            String content,
            String model,
            String reasoning,
            String tools,
            String stats,
            String deliverables,
            String toolCalls,
            String toolCallId) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(fit(MessageColumnLimits.CONTENT, content));
        message.setModel(model);
        message.setReasoning(fit(MessageColumnLimits.REASONING, reasoning));
        message.setTools(fit(MessageColumnLimits.TOOLS, tools));
        message.setToolCalls(fit(MessageColumnLimits.TOOL_CALLS, toolCalls));
        message.setToolCallId(toolCallId);
        message.setStats(fit(MessageColumnLimits.STATS, stats));
        message.setDeliverables(fit(MessageColumnLimits.DELIVERABLES, deliverables));
        message.setCreatedAt(LocalDateTime.now());
        DbRetry.run(
                () -> messageMapper.insert(message),
                DB_RETRY_ATTEMPTS,
                DB_RETRY_BASE_DELAY_MS,
                "消息落库（role=" + role + "）");
        return message;
    }

    /**
     * 回填某条 assistant 消息的工具卡 JSON（过程行：工具执行完毕后再更新）。
     *
     * <p>工具卡会累积整轮全部工具的完整结果（最占空间的一列），因此落库前同样按列容量裁剪，
     * 并具备与 {@link #save} 一致的瞬时故障重试。
     */
    public void updateTools(Long id, String tools) {
        ChatMessage message = new ChatMessage();
        message.setId(id);
        message.setTools(Objects.requireNonNullElse(fit(MessageColumnLimits.TOOLS, tools), ""));
        DbRetry.run(() -> messageMapper.updateById(message), DB_RETRY_ATTEMPTS, DB_RETRY_BASE_DELAY_MS, "工具卡落库");
    }

    /** 会话中最后一条 assistant 消息的正文；没有则返回 null。 */
    public String latestAssistantContent(Long sessionId) {
        ChatMessage message = messageMapper.selectOne(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .eq(ChatMessage::getRole, "assistant")
                .orderByDesc(ChatMessage::getId)
                .last("LIMIT 1"));
        return message == null ? null : message.getContent();
    }

    /** 按列的真实容量截断字段（列容量在首次使用时从 information_schema 探测）。 */
    private String fit(String column, String text) {
        return columnLimits.fit(column, text);
    }

    /**
     * 上下文占用估算（单位 k tokens）。
     *
     * <p>按当前上下文内的消息（正文 + 思考过程 + 工具调用；已压缩的更早原文不再计入）的字符数估算 token 数，
     * 中英文混排按 2 字符 ≈ 1 token 取整；总量上限取当前生效模型的上下文窗口（未配置则按默认 1000k）。
     */
    public ContextVO getContext(Long sessionId) {
        return getContext(sessionId, 0L);
    }

    /**
     * 上下文占用估算（单位 k tokens），并可为「正在生成、尚未落库」的内容补上增量。
     *
     * @param extraChars 尚未落库的实时内容字符数（见 {@code ChatStreamService#liveContextChars}）；
     *                   补上后，对话过程中的占用占比也能随生成实时增长
     */
    public ContextVO getContext(Long sessionId, long extraChars) {
        // 只读「最近压缩点之后」的消息：压缩点之前的原文已由摘要代表，既不计入占用、
        // 也不需要读出来。长会话下避免每次（前端 1s 轮询）都全量加载历史（含 MEDIUMTEXT）
        List<ChatMessage> messages = selectMessagesFrom(sessionId, messageMapper.selectLastSummaryId(sessionId));
        long chars = 0;
        for (ChatMessage m : messages) {
            chars += len(m.getContent());
            chars += len(m.getReasoning());
            chars += len(m.getTools());
        }
        // 正在生成、尚未落库的内容（思考/正文增量）也计入：对话过程中占比能实时增长
        chars += Math.max(0, extraChars);
        // 2 字符 ≈ 1 token，单位 k
        double used = Math.round(chars / 2.0 / 1000.0 * 10) / 10.0;
        int total = (int) Math.max(providerService.activeWindowTokens() / 1000L, 1);
        return new ContextVO(used, total);
    }

    private long len(String s) {
        return s == null ? 0 : s.length();
    }

    /**
     * 读取会话中 id 大于 {@code afterId} 的消息（按 id 升序）；{@code afterId} 为 null 时返回全部。
     *
     * <p>压缩点之后的消息才是模型的当前上下文，压缩前的原文只用于用户回看，
     * 因此读库范围可据此收窄（见 {@link MessageMapper#selectLastSummaryId}）。
     */
    private List<ChatMessage> selectMessagesFrom(Long sessionId, Long afterId) {
        LambdaQueryWrapper<ChatMessage> query = new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .gt(afterId != null, ChatMessage::getId, afterId)
                .orderByAsc(ChatMessage::getId);
        return messageMapper.selectList(query);
    }
    /**
     * 远程操作纪律提示：仅当会话绑定了服务器时注入。
     *
     * <p>为什么放在这里而不是做一条「技能」：技能是用户可编辑的提示词，而这段是<b>配合工具能力的安全约定</b>，
     * 必须随能力一起生效、不需要用户手工配置。用户想追加自己的运维约定，仍可用技能（技能注入在其后）。
     *
     * <p>内容刻意只讲纪律不讲能力清单（能力由工具 description 承担），避免重复占用上下文。
     */
    private String remotePromptOf(Long sessionId) {
        try {
            Long serverId = sessionService.serverIdOf(sessionId);
            if (serverId == null) {
                return null;
            }
            String serverName;
            try {
                serverName = remoteServerService.nameOf(serverId);
            } catch (Exception e) {
                serverName = "已绑定服务器";
            }
            return "你当前绑定的操作目标是远程服务器「" + serverName + "」，可通过 ssh_exec / ssh_read / ssh_write / ssh_upload 操作它。\n"
                    + "工作纪律（务必遵守）：\n"
                    + "1. 先观察再动手：不确定环境时先用只读命令探测（uname -a、df -h、free -m、systemctl status X、docker ps、ss -lntp、tail -n 50 日志）。\n"
                    + "2. 每一步只做一件小事，动作前先说明你要做什么、为什么。\n"
                    + "3. 改配置前先备份（ssh_write 默认会备份）；改完要 reload/restart 对应服务，并用只读命令验证结果。\n"
                    + "4. 命令必须非交互：禁止 vi/top/less 等交互程序；apt 需加 -y 与 DEBIAN_FRONTEND=noninteractive。\n"
                    + "5. 长任务（编译、下载）用 nohup 后台运行后再查询，不要在前台等到超时。\n"
                    + "6. 远程命令是否需要人工确认，取决于「设置-服务器」里的“命令执行策略”：默认「逐条确认」，"
                    + "此时每条命令都要等用户点「允许」；用户改成「只读自动」或「统一允许」后，符合条件的命令会被直接执行。"
                    + "用户可以选「我来执行」自己跑——此时你拿不到输出，"
                    + "不要假设该命令已成功，必须用只读命令自行核实实际状态；若未生效，可能是用户还没执行完，不要反复重试。\n"
                    + "7. 同一操作连续失败两次就停下，说明卡点与建议，不要死循环换着法子重试。\n"
                    + "8. 涉及删数据、改防火墙、动 SSH 配置等高风险操作时，先说明风险，并优先建议用户自己执行。\n"
                    + "9. 本轮结束时，系统会依据审计记录自动生成「执行了哪些命令、影响了什么」的总结，你无需自行罗列命令清单；"
                    + "请专注于说明结论、仍未解决的问题与建议的下一步。";
        } catch (Exception e) {
            // 提示注入失败不应阻断对话
            return null;
        }
    }

    /**
     * 组装模型调用所需的消息列表（OpenAI 格式）。
     *
     * <p>包含系统提示与按 token 估算预算截取的最新历史（已含本次新写入的用户消息）。
     * 历史中保留工具调用轮次：含 tool_calls 的 assistant 消息原样透传，后续 role=tool 的
     * 消息作为工具结果回传，保证模型能"看到"上一轮它调用过哪些工具及结果。
     * 超预算时按「优先保留最新」丢弃更早记录；单条超大消息（工具结果/文件内容）发送前截断，
     * DB 中的原文不受影响。
     */
    public List<Map<String, Object>> buildLlmMessages(Long sessionId) {
        // 压缩点（role=summary）本身也要读出来：它既标记上下文起点，也是注入模型的摘要正文。
        // 因此读库范围收窄到「最近压缩点及其之后」，压缩前的原文不再加载（长会话显著省内存与 IO）。
        Long summaryId = messageMapper.selectLastSummaryId(sessionId);
        List<ChatMessage> history =
                summaryId == null ? selectMessagesFrom(sessionId, null) : selectMessagesFrom(sessionId, summaryId - 1);

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        // 内置能力清单：紧跟在默认系统提示之后（技能指令由 ChatStreamService 再插到更后面）
        messages.add(Map.of("role", "system", "content", BUILTIN_PROMPT));
        // 大内容写入约定：与内置能力清单同属「工具使用规范」，紧随其后注入
        messages.add(Map.of("role", "system", "content", LARGE_CONTENT_PROMPT));
        // 远程操作纪律：只在会话绑定了服务器时才注入，避免无关对话被这段规则占额度
        String remotePrompt = remotePromptOf(sessionId);
        if (remotePrompt != null) {
            messages.add(Map.of("role", "system", "content", remotePrompt));
        }

        // 最近一次压缩点之后才是模型可见的历史；压缩摘要以 system 提示注入，原文不再发送
        int summaryIdx = lastSummaryIndex(history);
        if (summaryIdx >= 0) {
            messages.add(Map.of(
                    "role",
                    "system",
                    "content",
                    SUMMARY_PREFIX + history.get(summaryIdx).getContent()));
        }
        int start = historyStartIndex(history, summaryIdx + 1);
        for (int i = start; i < history.size(); i++) {
            ChatMessage m = history.get(i);
            switch (m.getRole() == null ? "" : m.getRole()) {
                case "user" -> {
                    String content = truncateContent(m.getContent());
                    if (content.isEmpty()) continue;
                    messages.add(Map.of("role", "user", "content", content));
                }
                case "assistant" -> {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", "assistant");
                    msg.put("content", truncateContent(m.getContent()));
                    if (!isBlank(m.getToolCalls())) {
                        msg.put("tool_calls", parse(m.getToolCalls()));
                    }
                    messages.add(msg);
                }
                case "tool" -> messages.add(Map.of(
                        "role",
                        "tool",
                        "tool_call_id",
                        m.getToolCallId() == null ? "" : m.getToolCallId(),
                        "content",
                        truncateContent(m.getContent())));
                default -> {
                    // 未知角色忽略
                }
            }
        }
        return sanitizeToolSequences(sessionId, messages);
    }

    /**
     * 从历史中挑选发给模型的起始位置：优先保留最新消息，累计估算不超过当前模型的
     * 历史预算（见 {@link ProviderService#historyBudgetTokens}）；起始点对齐到 user 消息，
     * 避免从工具调用中间截断。
     */
    private int historyStartIndex(List<ChatMessage> history, int from) {
        int n = history.size();
        if (n == 0) {
            return 0;
        }
        // 压缩点之后的（索引 ≥ from 的）消息才是候选历史
        int min = Math.max(0, Math.min(from, n));
        long budgetChars = (long) providerService.historyBudgetTokens() * 2;
        long used = 0;
        int start = n;
        for (int i = n - 1; i >= min; i--) {
            long cost = len(history.get(i).getContent()) + len(history.get(i).getToolCalls());
            if (used + cost > budgetChars) {
                break;
            }
            used += cost;
            start = i;
        }
        if (start == n) {
            // 单条消息即超预算：仍保留最后一条（正文发送前会被 MAX_MSG_CHARS 截断）
            start = Math.max(min, n - 1);
        }
        // 窗口起点推进到最近的 user 消息，保证从完整一轮开始，工具调用序列成对
        while (start < n && !"user".equals(history.get(start).getRole())) {
            start++;
        }
        return start;
    }

    /** 最近一次压缩点（role=summary）在历史中的下标；从未压缩过时为 -1。history 须按 id 升序。 */
    public static int lastSummaryIndex(List<ChatMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (ROLE_SUMMARY.equals(history.get(i).getRole())) {
                return i;
            }
        }
        return -1;
    }

    /** 当前模型上下文在历史中的起点：最近一次压缩点（含摘要本身）；从未压缩过时为 0。 */
    static int contextStartIndex(List<ChatMessage> history) {
        return Math.max(lastSummaryIndex(history), 0);
    }

    /**
     * 当前模型上下文实际包含的消息（最近一次压缩点起的全部消息，按 id 升序）。
     *
     * <p>供上下文压缩服务读取「需要被汇总的内容」：压缩点之前的原文已由摘要代表。
     */
    public List<ChatMessage> contextMessages(Long sessionId) {
        // 同样只读最近压缩点起的内容：压缩服务汇总的正是这一段
        Long summaryId = messageMapper.selectLastSummaryId(sessionId);
        return selectMessagesFrom(sessionId, summaryId == null ? null : summaryId - 1);
    }

    /** 单条正文发送给模型前的长度截断（仅影响请求体，不影响落库原文）。 */
    private String truncateContent(String content) {
        if (content == null || content.isEmpty()) {
            return content == null ? "" : content;
        }
        if (content.length() <= MAX_MSG_CHARS) {
            return content;
        }
        return content.substring(0, MAX_MSG_CHARS) + TRUNC_SUFFIX;
    }

    /**
     * 净化发给模型的消息序列：跳过「不完整」的工具调用记录。
     *
     * <p>会话若在工具调用中途被中断（用户停止 / 进程崩溃），数据库中可能残留
     * 「带 tool_calls 的 assistant 消息后缺少对应的 role=tool 响应」的孤立记录。
     * OpenAI 兼容接口要求 assistant(tool_calls) 之后必须紧跟覆盖全部 tool_call_id 的
     * tool 消息，直接透传会返回 400（insufficient tool messages following tool_calls）。
     * 此处对该类不完整序列（assistant 及紧随其后的 tool 消息）整体跳过，仅影响本轮
     * 模型上下文，不删除已展示的历史消息。
     */
    private List<Map<String, Object>> sanitizeToolSequences(Long sessionId, List<Map<String, Object>> messages) {
        if (messages.size() <= 1) {
            return messages;
        }
        List<Map<String, Object>> clean = new ArrayList<>(messages.size());
        clean.add(messages.get(0)); // system 提示
        int i = 1;
        while (i < messages.size()) {
            Map<String, Object> msg = messages.get(i);
            if (!isAssistantWithToolCalls(msg)) {
                if ("tool".equals(roleOf(msg))) {
                    // 孤立 tool 消息（前序 assistant(tool_calls) 缺失/已被跳过）：无法挂载，丢弃
                    log.warn("会话 {} 存在孤立的 tool 消息（tool_call_id={}），已从模型上下文中跳过", sessionId, msg.get("tool_call_id"));
                } else {
                    clean.add(msg);
                }
                i++;
                continue;
            }
            // assistant(tool_calls)：收集其要求回应的 id 与紧随其后的连续 tool 消息
            Set<String> expected = new HashSet<>();
            for (Object c : (List<?>) msg.get("tool_calls")) {
                if (c instanceof Map<?, ?> call && call.get("id") != null) {
                    expected.add(String.valueOf(call.get("id")));
                }
            }
            Set<String> responded = new HashSet<>();
            List<Map<String, Object>> toolMsgs = new ArrayList<>();
            int j = i + 1;
            while (j < messages.size() && "tool".equals(roleOf(messages.get(j)))) {
                Map<String, Object> toolMsg = messages.get(j);
                toolMsgs.add(toolMsg);
                if (toolMsg.get("tool_call_id") != null) {
                    responded.add(String.valueOf(toolMsg.get("tool_call_id")));
                }
                j++;
            }
            if (!expected.isEmpty() && responded.containsAll(expected)) {
                clean.add(msg);
                clean.addAll(toolMsgs);
            } else {
                log.warn(
                        "会话 {} 存在不完整的工具调用记录（需响应 {} 个，实际 {} 个），" + "已跳过该 assistant 及 {} 条 tool 消息以兼容上游接口",
                        sessionId,
                        expected.size(),
                        responded.size(),
                        toolMsgs.size());
            }
            i = j;
        }
        return clean;
    }

    /** 判断是否为带 tool_calls 的 assistant 消息。 */
    private boolean isAssistantWithToolCalls(Map<String, Object> msg) {
        if (!"assistant".equals(roleOf(msg))) {
            return false;
        }
        Object toolCalls = msg.get("tool_calls");
        return toolCalls instanceof List<?> calls && !calls.isEmpty();
    }

    private String roleOf(Map<String, Object> msg) {
        Object role = msg.get("role");
        return role == null ? "" : String.valueOf(role);
    }

    private MessageVO toVO(ChatMessage message) {
        return new MessageVO(
                message.getId(),
                message.getRole(),
                HHMM.format(message.getCreatedAt()),
                message.getModel(),
                message.getContent(),
                parseJson(message.getReasoning()),
                parseJson(message.getTools()),
                parseJson(message.getStats()),
                parseJson(message.getDeliverables()));
    }

    private Object parseJson(String json) {
        if (isBlank(json)) return null;
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            log.warn("解析消息 JSON 失败: {}", e.getMessage());
            return null;
        }
    }

    private Object parse(String json) {
        return parseJson(json);
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
