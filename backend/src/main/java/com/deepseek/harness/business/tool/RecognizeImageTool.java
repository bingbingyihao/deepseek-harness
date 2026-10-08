package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.ImageRecognitionService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 只读工具：用多模态模型（默认通义千问 VL）识别图片内容。
 *
 * <p>属性归类为 {@link ToolRegistry#CAP_READ}：它只读取图片并返回文本，不修改工作区，
 * 因此「只读」及以上权限均可用，与 read_file 一致；同时默认需要用户在「设置-图片识别」
 * 中显式启用，未启用时该工具不会下发给模型（见 ChatStreamService）。
 */
@Component
@RequiredArgsConstructor
public class RecognizeImageTool implements Tool {

    /** 工具名常量（ChatStreamService 过滤未启用时的工具定义也会用到）。 */
    public static final String NAME = "recognize_image";

    private final ImageRecognitionService imageRecognitionService;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "识别图片内容（截图 / 照片 / 图表 / 扫描件），返回图中的文字转写与内容描述。"
                + "当用户提供了图片（工作区内的图片路径、已上传附件的 key，或图片链接 data URL）"
                + "并需要你「看图」时使用。images 中每项可以是："
                + "①工作区内图片的相对路径（如 assets/login.png）；"
                + "②已上传附件的 key（上传附件接口返回的 key，如 attachments/202601/xxx.png）；"
                + "③data:image/png;base64,… 形式的内联图片。"
                + "一次可传多张（有数量上限），prompt 用于说明需要重点提取的信息（缺省为「完整转写文字+描述内容」）。"
                + "识别结果会作为工具结果返回给你，请据此继续完成任务。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_READ;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "images",
                        Map.of(
                                "type",
                                "array",
                                "items",
                                Map.of("type", "string"),
                                "description",
                                "图片来源列表：工作区内相对路径 / 附件 key / data URL"),
                        "prompt",
                        Map.of("type", "string", "description", "识别要求（可选）。如「只提取表格内容并转成 markdown」「描述这个报错截图的原因」"),
                        "kind",
                        Map.of(
                                "type",
                                "string",
                                "description",
                                "来源类型（可选）：auto（默认，自动判断）/ path（工作区路径）/ attachment（附件 key）/ url（公网图片，需在设置中开启）/ data（data URL）")),
                "required",
                List.of("images"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        List<String> images = readImages(args);
        if (images.isEmpty()) {
            return ToolResult.error("缺少参数 images：请提供至少一张图片（工作区相对路径 / 附件 key / data URL）");
        }
        String prompt = textOf(args, "prompt");
        String kind = textOf(args, "kind");
        try {
            ImageRecognitionService.Recognition result = imageRecognitionService.recognize(images, prompt, kind, ctx);
            StringBuilder sb = new StringBuilder();
            sb.append("图片识别结果（模型 ")
                    .append(result.model())
                    .append("，共 ")
                    .append(result.imageCount())
                    .append(" 张，耗时 ")
                    .append(String.format("%.1fs", result.elapsedMs() / 1000.0))
                    .append("）：\n\n");
            sb.append(result.text()).append('\n');
            long totalTokens = longOf(result.usage(), "total_tokens");
            if (totalTokens > 0) {
                sb.append("\n（本次识别消耗 ").append(totalTokens).append(" tokens）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (Exception e) {
            return ToolResult.error(e.getMessage() == null ? "图片识别失败" : e.getMessage());
        }
    }

    /** 读取 images 参数：兼容字符串数组与单个字符串。 */
    private List<String> readImages(JsonNode args) {
        List<String> images = new ArrayList<>();
        JsonNode node = args == null ? null : args.get("images");
        if (node == null || node.isNull()) {
            return images;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item != null && !item.isNull() && !item.asText().isBlank()) {
                    images.add(item.asText().trim());
                }
            }
            return images;
        }
        if (node.isTextual() && !node.asText().isBlank()) {
            images.add(node.asText().trim());
        }
        return images;
    }

    private String textOf(JsonNode args, String field) {
        JsonNode node = args == null ? null : args.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        String text = node.asText();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private long longOf(Map<String, Object> usage, String key) {
        Object value = usage == null ? null : usage.get(key);
        return value instanceof Number num ? num.longValue() : 0L;
    }
}
