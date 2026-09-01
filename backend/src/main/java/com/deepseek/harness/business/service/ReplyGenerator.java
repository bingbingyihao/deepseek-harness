package com.deepseek.harness.business.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.stereotype.Component;

/**
 * 模拟助手回复生成器。
 *
 * <p>当前阶段尚未接入真实 LLM，由本生成器产出与前端 mock 行为一致的结构化回复
 * （思考过程 / 工具调用 / 正文 / 统计），并通过 {@code chunks} 支持 SSE 流式下发。
 * 后续接入真实模型时替换 {@link #generate} 的实现即可。
 */
@Component
public class ReplyGenerator {

    @Data
    @AllArgsConstructor
    public static class GeneratedReply {
        private Map<String, Object> reasoning;
        private List<Map<String, Object>> tools;
        private String content;
        private Map<String, Object> stats;
        private List<Map<String, Object>> deliverables;
        private List<String> chunks;
    }

    private static final List<Map<String, Object>> TEMPLATES = List.of(
            buildTemplate(
                    Map.of(
                            "summary",
                            "思考 3 步 · 1.1s",
                            "steps",
                            List.of(
                                    Map.of("title", "解析需求", "detail", "拆解用户指令的关键意图，确认本次任务的目标与约束。"),
                                    Map.of("title", "检索上下文", "detail", "结合当前会话历史与项目结构，定位与问题相关的文件与配置。"),
                                    Map.of("title", "制定方案", "detail", "基于最佳实践给出可执行的步骤，并预估改动的影响面。"))),
                    List.of(
                            Map.of(
                                    "name", "read_file",
                                    "title", "读取相关配置文件",
                                    "status", "done",
                                    "duration", "0.2s",
                                    "detail", "扫描了项目目录，定位到 package.json、vite.config.js 等关键文件。"),
                            Map.of(
                                    "name", "run_command",
                                    "title", "执行快速验证命令",
                                    "status", "done",
                                    "duration", "1.4s",
                                    "detail", "验证当前环境状态，输出正常。"))),
            buildTemplate(
                    Map.of(
                            "summary",
                            "思考 2 步 · 0.6s",
                            "steps",
                            List.of(
                                    Map.of("title", "理解目标", "detail", "明确用户希望达成的结果，判断是否需要读写文件或执行命令。"),
                                    Map.of("title", "给出结论", "detail", "基于已有信息直接给出简洁、可执行的回答。"))),
                    null));

    /** 构造模板（Map.of 不允许 null value，故单独构建以支持 tools 为空）。 */
    private static Map<String, Object> buildTemplate(Map<String, Object> reasoning, List<Map<String, Object>> tools) {
        Map<String, Object> template = new HashMap<>();
        template.put("reasoning", reasoning);
        template.put("tools", tools);
        return template;
    }

    private static String buildContent(String question) {
        String brief = question.trim().length() > 40 ? question.trim().substring(0, 40) : question.trim();
        return """
                关于「%s」：

                这是一个很常见的问题，关键点如下：

                1. **先定位根因**：从配置和日志入手，通常能快速缩小范围
                2. **小步验证**：改动尽量小，一次验证一个假设
                3. **善用工具**：read_file / run_command 可以帮你把信息查清楚再下结论

                如果需要，我可以继续深入分析或直接帮你动手改。"""
                .formatted(brief);
    }

    private static Map<String, Object> buildStats(List<Map<String, Object>> tools) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("turns", 1);
        stats.put("steps", 6 + rnd.nextInt(6));
        stats.put("llmTime", String.format("%.1fs", 8 + rnd.nextDouble(22)));
        stats.put("toolTime", tools != null ? String.format("%.1fs", 0.5 + rnd.nextDouble(3.5)) : "0.0s");
        stats.put("firstToken", String.format("%.1fs", 0.3 + rnd.nextDouble(0.9)));
        stats.put("tokPerSec", String.format("%.1f", 28 + rnd.nextDouble(18)));
        stats.put("cacheHit", (40 + rnd.nextInt(56)) + "%");
        stats.put("inputTokens", String.format("%.1fk", 1.5 + rnd.nextDouble(3.5)));
        stats.put("outputTokens", String.format("%.1fk", 0.3 + rnd.nextDouble(0.9)));
        return stats;
    }

    /** 将长文本切成适合流式下发的片段（按行/句子，兼顾 markdown 结构）。 */
    private static List<String> splitContent(String text, int size) {
        List<String> chunks = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        for (char ch : text.toCharArray()) {
            buffer.append(ch);
            if (buffer.length() >= size && (ch == ' ' || ch == '\n' || ch == '`' || ch == '|')) {
                chunks.add(buffer.toString());
                buffer.setLength(0);
            }
        }
        if (buffer.length() > 0) {
            chunks.add(buffer.toString());
        }
        return chunks;
    }

    /** 生成一次完整的模拟回复。 */
    public GeneratedReply generate(String userContent) {
        Map<String, Object> tpl = TEMPLATES.get(ThreadLocalRandom.current().nextInt(TEMPLATES.size()));
        @SuppressWarnings("unchecked")
        Map<String, Object> reasoning = (Map<String, Object>) tpl.get("reasoning");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) tpl.get("tools");
        String content = buildContent(userContent);
        Map<String, Object> stats = buildStats(tools);
        return new GeneratedReply(reasoning, tools, content, stats, null, splitContent(content, 24));
    }
}
