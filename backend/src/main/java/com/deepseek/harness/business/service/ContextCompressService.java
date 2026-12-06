package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 上下文压缩服务：把会话已有的对话汇总成一份结构化摘要，作为后续对话的上下文起点。
 *
 * <p>与「导入到新对话继续」（{@link SessionService#handoff}）不同，压缩发生在原会话内：
 * 原文仍完整保留在记录中（可回看、可复制），但不再进入模型上下文 —— 模型只看到摘要本身以及
 * 压缩点之后的新消息，因此后续每轮的输入 token 明显变少。
 *
 * <p>压缩不绑定 80% 阈值：只要上下文里还有对话内容，用户就可以在任意占用率下手动触发。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ContextCompressService {

    /** 摘要生成提示：只保留后续对话还需要的信息，不编造、省略过程细节。 */
    private static final String SYSTEM_PROMPT = "你是对话上下文压缩助手。请把用户与编程助手的历史对话压缩成一份结构化摘要，供后续对话继续使用，"
            + "必须保留以下信息：\n"
            + "1. 用户的总体目标与当前需求（含重要约束、偏好与明确要求）；\n"
            + "2. 已完成的工作（改动的文件路径、执行过的关键命令与结论）；\n"
            + "3. 关键决定与原因（含被否决的方案及原因）；\n"
            + "4. 尚未完成的事项与下一步计划；\n"
            + "5. 需要长期记住的事实（接口/字段/配置/版本、目录结构、环境约定等）。\n"
            + "要求：用中文与 markdown 小标题+要点列表输出；只保留对后续对话有用的信息，"
            + "省略寒暄与冗长过程细节；不要编造对话中没有出现的信息；篇幅控制在 800 字以内。";

    /** 送入摘要模型的对话文本硬上限（字符）：实际值还会按当前模型窗口进一步下调。 */
    private static final int MAX_TRANSCRIPT_CHARS = 80_000;

    /** 单条消息进入摘要文本时的截断长度（字符）。 */
    private static final int MAX_MESSAGE_CHARS = 6_000;

    /** 摘要正文上限（字符）：避免摘要本身过大反而占了上下文。 */
    private static final int MAX_SUMMARY_CHARS = 16_000;

    private final MessageService messageService;
    private final SessionService sessionService;
    private final ProviderService providerService;
    private final ChatStreamService chatStreamService;
    private final DeepSeekClient deepSeekClient;
    private final ObjectMapper objectMapper;

    /**
     * 手动压缩会话上下文：把当前上下文里的对话汇总为一条摘要（role=summary），
     * 摘要成为后续模型上下文的起点。
     *
     * @return 压缩后的上下文占用（供前端立即刷新占用条）
     */
    /**
     * 取会话归属人 id；会话不存在时返回 {@code null}（交由 sessionService.require 抛 404）。
     *
     * <p>历史会话 user_id 可能为 NULL，此时回退到部署级配置，与升级前行为一致。
     */
    private Long ownerOf(Long sessionId) {
        try {
            var session = sessionService.require(sessionId);
            return session == null ? null : session.getUserId();
        } catch (Exception e) {
            // 归属人只是「用谁家的模型」这一件事，取不到不该让压缩整体失败：
            // 下面 sessionService.require 会给出准确的 404 文案。
            return null;
        }
    }

    public ContextVO compress(Long sessionId) {
        sessionService.require(sessionId);
        if (chatStreamService.isRunning(sessionId)) {
            throw new BizException(409, "该会话正在生成回复，请先停止或等待完成后再压缩上下文");
        }
        List<ChatMessage> context = messageService.contextMessages(sessionId);
        int covered = 0;
        for (ChatMessage message : context) {
            if (!MessageService.ROLE_SUMMARY.equals(message.getRole())) {
                covered++;
            }
        }
        if (covered == 0) {
            throw new BizException(400, "当前会话还没有可压缩的对话内容");
        }
        double beforeK = messageService.getContext(sessionId).getUsed();
        String transcript = clip(buildTranscript(context), maxTranscriptChars());
        String summary = summarize(transcript, ownerOf(sessionId));
        String stats = statsJson(beforeK, summary, covered);
        messageService.save(
                sessionId,
                MessageService.ROLE_SUMMARY,
                summary,
                providerService.resolveEndpoint(ownerOf(sessionId)).model(),
                null,
                null,
                stats,
                null,
                null,
                null);
        ContextVO after = messageService.getContext(sessionId);
        log.info("会话 {} 的上下文已压缩：{}k → {}k tokens（汇总 {} 条消息）", sessionId, beforeK, after.getUsed(), covered);
        return after;
    }

    /**
     * 调用当前生效模型生成压缩摘要（强制关闭深度思考：摘要不需要推理链，可显著降低耗时）。
     *
     * <p>端点必须按<b>会话归属人</b>解析：模型提供商自 user-isolation 改造后是按 user_id
     * 隔离的，用无参 {@code resolveEndpoint()} 会退化成部署级 yml 配置（DEEPSEEK_API_KEY），
     * 于是「用户配了模型、压缩却连不上」——与项目群调度是同一个坑。
     */
    private String summarize(String transcript, Long ownerId) {
        DeepSeekClient.Endpoint base = providerService.resolveEndpoint(ownerId);
        DeepSeekClient.Endpoint endpoint = new DeepSeekClient.Endpoint(
                base.baseUrl(), base.apiKey(), base.model(), false, base.timeoutSeconds(), base.idleTimeoutSeconds());

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        messages.add(Map.of("role", "user", "content", "以下是需要压缩的历史对话：\n\n" + transcript + "\n\n请输出压缩摘要。"));

        StringBuilder out = new StringBuilder();
        deepSeekClient.streamChat(
                endpoint,
                messages,
                null,
                delta -> {
                    if (delta.content() != null) {
                        out.append(delta.content());
                    }
                },
                ignored -> {},
                ignored -> {},
                null);
        String summary = out.toString().trim();
        if (summary.isEmpty()) {
            throw new BizException(502, "模型未返回摘要内容，本次压缩未生效");
        }
        return summary.length() > MAX_SUMMARY_CHARS ? summary.substring(0, MAX_SUMMARY_CHARS) : summary;
    }

    /**
     * 把当前上下文拼成摘要输入文本：用户提问与助手回复（含过程行的播报正文）保留完整语义，
     * 工具调用只保留「调用了哪些工具」的动作脉络 —— 工具输出信息密度低且极占 token。
     * 长度上限由调用方按模型窗口裁剪（见 {@link #clip}）。
     */
    String buildTranscript(List<ChatMessage> context) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage message : context) {
            String role = message.getRole() == null ? "" : message.getRole();
            if (MessageService.ROLE_SUMMARY.equals(role)) {
                appendSection(sb, "【此前的压缩摘要】", message.getContent());
            } else if ("user".equals(role)) {
                appendSection(sb, "### 用户", message.getContent());
            } else if ("assistant".equals(role)) {
                appendSection(sb, "### 助手", message.getContent());
                String titles = toolTitles(message.getTools());
                if (!titles.isEmpty()) {
                    sb.append("（助手调用工具：").append(titles).append("）\n\n");
                }
            }
        }
        return sb.toString().trim();
    }

    private void appendSection(StringBuilder sb, String title, String content) {
        String text = trimTo(content, MAX_MESSAGE_CHARS);
        if (text.isEmpty()) {
            return;
        }
        sb.append(title).append('\n').append(text).append("\n\n");
    }

    /** 超长对话文本保留开头（目标）与结尾（最近进展），中段省略。 */
    private String clip(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int head = maxChars / 3;
        int tail = maxChars - head;
        return text.substring(0, head) + "\n\n…（中段内容因过长省略）…\n\n" + text.substring(text.length() - tail);
    }

    /** 摘要输入长度上限：按当前模型的历史预算自适应（小窗口模型不会被撑爆），并受硬上限约束。 */
    private int maxTranscriptChars() {
        return Math.max(8_000, Math.min(MAX_TRANSCRIPT_CHARS, providerService.historyBudgetTokens() * 2 - 2_000));
    }

    /** 从过程行的工具卡 JSON 中提取工具标题（最多 6 个），用于保留动作脉络。 */
    private String toolTitles(String toolsJson) {
        if (isBlank(toolsJson)) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(toolsJson);
            if (!node.isArray()) {
                return "";
            }
            List<String> titles = new ArrayList<>();
            for (JsonNode card : node) {
                String title = card.path("title").asText("");
                if (!title.isEmpty()) {
                    titles.add(title);
                }
                if (titles.size() >= 6) {
                    break;
                }
            }
            return String.join("；", titles);
        } catch (Exception e) {
            return "";
        }
    }

    /** 压缩卡片的元信息：汇总条数与压缩前/后占用（前端展示「释放了多少上下文」）。 */
    private String statsJson(double beforeK, String summary, int covered) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("messages", covered);
        stats.put("beforeK", round1(beforeK));
        stats.put("afterK", round1(summary.length() / 2.0 / 1000.0));
        try {
            return objectMapper.writeValueAsString(stats);
        } catch (Exception e) {
            log.warn("生成压缩统计 JSON 失败: {}", e.getMessage());
            return null;
        }
    }

    private double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }

    private String trimTo(String text, int max) {
        String value = text == null ? "" : text.trim();
        return value.length() > max ? value.substring(0, max) + "…（已截断）" : value;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
