package com.deepseek.harness.business.service;

import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 单个会话的对话记录导出（markdown）。
 *
 * <p><b>为什么需要它</b>：工作区能导 ZIP、项目群能导完整记录，唯独「把这一个会话的对话
 * 导出成一份可读文档」没有出口。而这是最常用的一个动作——归档排查过程、贴给同事看、
 * 写周报时引用、或准备换工具时把上下文带走。成本也最低：不涉及文件打包，只是把消息
 * 按顺序转成 markdown。
 *
 * <p><b>为什么只导 user / assistant，跳过 tool 与过程行</b>：tool 消息是给模型看的结果载荷，
 * 动辄几十 KB 的原始输出，人读起来毫无价值；过程行的空壳（只有 tool_calls、没有正文）同理。
 * 工具调用保留成一行摘要（调了什么、目标是什么），既留住了「它做过什么」的脉络，
 * 又不会让导出文件变成日志转储。
 *
 * <p>输出为纯文本 markdown，由 controller 以附件形式下载，不落盘、不缓存。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionExportService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 单条工具摘要的最大展示字符数：够看出「它对哪个文件做了什么」即可。 */
    private static final int TOOL_SUMMARY_CHARS = 160;

    /**
     * 把会话记录写成 markdown。
     *
     * @param session 会话
     * @param workspace 该会话的工作区（可为 null：未绑定工作区的临时会话）
     * @param messages 该会话的全部消息（按 id 升序，即真实发生顺序）
     * @return markdown 全文
     */
    public String toMarkdown(ChatSession session, Workspace workspace, List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder(4096);
        String title =
                StringUtils.hasText(session.getTitle()) ? session.getTitle().trim() : "新会话";
        sb.append("# ").append(title).append("\n\n");

        // 头部元信息：看文档的人需要知道这份记录是什么时候、在哪个目录里产生的
        sb.append("- 会话标识：").append(nullToDash(session.getUuid())).append('\n');
        if (session.getCreatedAt() != null) {
            sb.append("- 创建时间：").append(TS.format(session.getCreatedAt())).append('\n');
        }
        if (session.getUpdatedAt() != null) {
            sb.append("- 最后活跃：").append(TS.format(session.getUpdatedAt())).append('\n');
        }
        if (workspace != null && StringUtils.hasText(workspace.getPath())) {
            sb.append("- 工作区：`").append(workspace.getPath().trim()).append("`\n");
        }
        sb.append("- 消息条数：").append(messages == null ? 0 : messages.size()).append(" 条\n");
        sb.append("- 导出时间：").append(TS.format(java.time.LocalDateTime.now())).append('\n');
        sb.append("\n---\n\n");

        if (messages == null || messages.isEmpty()) {
            sb.append("_（这个会话还没有任何消息）_\n");
            return sb.toString();
        }

        int turn = 0;
        for (ChatMessage message : messages) {
            appendMessage(sb, message, turn);
            if ("user".equals(message.getRole())) {
                turn += 1;
            }
        }
        return sb.toString();
    }

    /** 追加一条消息；不适于展示的角色直接跳过。 */
    private void appendMessage(StringBuilder sb, ChatMessage message, int turn) {
        String role = message.getRole();
        if ("user".equals(role)) {
            // 提问用二级标题并带序号：长文档里翻找「第几问」比翻找小标题快
            sb.append("## 提问 ").append(turn + 1).append("\n\n");
            sb.append(content(message)).append("\n\n");
            return;
        }
        if ("summary".equals(role)) {
            // 上下文压缩点：标注出来，读者才知道「这之前的历史只剩摘要了」
            sb.append("> **上下文已压缩**：以下摘要替代了更早的对话内容。\n\n");
            sb.append(content(message)).append("\n\n");
            return;
        }
        if (!"assistant".equals(role)) {
            // tool 消息是给模型看的执行结果载荷，人读无价值：跳过
            return;
        }
        String text = content(message);
        if (StringUtils.hasText(text)) {
            sb.append("### 助手\n\n").append(text.trim()).append("\n\n");
        }
        // 工具调用摘要：让读者看到「它做过什么」，但不铺开原始输出
        String toolSummary = toolSummary(message);
        if (StringUtils.hasText(toolSummary)) {
            sb.append("<details><summary>工具调用</summary>\n\n")
                    .append(toolSummary)
                    .append("\n</details>\n\n");
        }
    }

    /** 消息正文（trim 后返回；空内容返回空串而不是 null，便于直接拼接）。 */
    private String content(ChatMessage message) {
        String value = message.getContent();
        return value == null ? "" : value.trim();
    }

    /**
     * 从 tools / tool_calls 字段里提炼一句「调用了什么、目标是什么」。
     *
     * <p>两个字段的用途不同：{@code tools} 是展示用工具卡（含运行状态与结果摘要），
     * {@code tool_calls} 是 OpenAI 格式的调用参数。优先用前者（它带结果状态），
     * 取不到再退回后者。两者都解析失败时返回空串——导出不该因为一条脏数据失败。
     */
    private String toolSummary(ChatMessage message) {
        String tools = message.getTools();
        if (StringUtils.hasText(tools)) {
            // 只做轻量提取而不反序列化：导出是纯展示，不值得为一个摘要引入 DTO。
            // 逐个抓 name 字段，避免把整个 JSON（可能几十 KB）塞进文档。
            String names = extractJsonStringFields(tools, "name");
            if (StringUtils.hasText(names)) {
                return truncate("- 调用工具：" + names);
            }
        }
        String calls = message.getToolCalls();
        if (StringUtils.hasText(calls)) {
            String names = extractJsonStringFields(calls, "name");
            if (StringUtils.hasText(names)) {
                return truncate("- 调用工具：" + names);
            }
        }
        return "";
    }

    /**
     * 从 JSON 文本里抓取某个字符串字段的全部取值并去重（保持首次出现顺序）。
     *
     * <p>为什么不用 Jackson：这里只需要「把 name 值列出来」，而 tools 字段可能是
     * 任意历史格式（版本升级中改过结构），严格反序列化反而更容易整条失败。
     * 用极简扫描拿到可读结果即可，拿不到就退化为空——展示层不需要精确。
     */
    private String extractJsonStringFields(String json, String field) {
        String needle = "\"" + field + "\"";
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        int from = 0;
        while (true) {
            int at = json.indexOf(needle, from);
            if (at < 0) {
                break;
            }
            from = at + needle.length();
            int colon = json.indexOf(':', from);
            if (colon < 0) {
                break;
            }
            int quote = json.indexOf('"', colon + 1);
            if (quote < 0) {
                break;
            }
            int end = json.indexOf('"', quote + 1);
            if (end < 0) {
                break;
            }
            String value = json.substring(quote + 1, end).trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
            from = end + 1;
        }
        return String.join("、", values);
    }

    private String truncate(String value) {
        if (value.length() <= TOOL_SUMMARY_CHARS) {
            return value;
        }
        return value.substring(0, TOOL_SUMMARY_CHARS) + "…";
    }

    private String nullToDash(String value) {
        return StringUtils.hasText(value) ? value.trim() : "—";
    }

    /**
     * 把 markdown 写到输出流（UTF-8）。
     *
     * <p>单独提供是为了让 controller 只负责「设响应头 + 交给这个方法」，
     * 不在 controller 里出现编码与流的细节。
     */
    public void write(String markdown, OutputStream out) throws IOException {
        out.write(markdown.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * 导出文件名：优先用会话标题，去掉文件系统非法字符并限长。
     *
     * <p>标题是用户可控的（也可能是首条消息自动生成），必须净化后才能进
     * {@code Content-Disposition}，否则会出现路径分隔符或响应头注入。
     */
    public String fileName(ChatSession session) {
        String title =
                StringUtils.hasText(session.getTitle()) ? session.getTitle().trim() : "会话";
        String safe = title.replaceAll("[\\\\/:*?\"<>|\r\n\t]", "_").trim();
        if (safe.isEmpty()) {
            safe = "会话";
        }
        if (safe.length() > 60) {
            safe = safe.substring(0, 60);
        }
        return safe + ".md";
    }
}
