package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * DeepSeek API 客户端（OpenAI 兼容 {@code chat/completions}，流式）。
 *
 * <p>负责向 DeepSeek 发起真实模型调用，逐条解析上游 SSE 增量并通过回调下发：
 * reasoning_content（思考内容）与 content（正文）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeepSeekClient {

    private final DeepSeekProperties props;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** 一次流式增量。 */
    public record Delta(String reasoning, String content) {}

    /**
     * 调用 DeepSeek 对话接口（流式）。
     *
     * @param messages 消息列表（含 system 提示，OpenAI 格式）
     * @param onDelta 每个增量回调（思考 / 正文）
     * @param onUsage 最终 usage 回调（可能为 null）
     */
    public void streamChat(
            List<Map<String, String>> messages, Consumer<Delta> onDelta, Consumer<Map<String, Object>> onUsage) {
        if (props.getApiKey() == null || props.getApiKey().isBlank()) {
            throw new BizException(500, "未配置 DeepSeek API Key，请设置环境变量 DEEPSEEK_API_KEY");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getModel());
        body.put("messages", messages);
        body.put("stream", true);
        if (props.isThinkingEnabled()) {
            body.put("thinking", Map.of("type", "enabled"));
        }

        HttpRequest request;
        try {
            String json = objectMapper.writeValueAsString(body);
            request = HttpRequest.newBuilder()
                    .uri(URI.create(props.getBaseUrl() + "/chat/completions"))
                    .timeout(Duration.ofSeconds(props.getTimeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("Authorization", "Bearer " + props.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            throw new BizException(500, "构建模型请求失败: " + e.getMessage());
        }

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new BizException(502, "连接 DeepSeek API 失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(502, "请求被中断");
        }

        if (response.statusCode() != 200) {
            String errBody = readErrorBody(response.body());
            log.error("DeepSeek API 调用失败: status={}, body={}", response.statusCode(), errBody);
            throw new BizException(502, "模型调用失败（HTTP " + response.statusCode() + "）");
        }

        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || data.equals("[DONE]")) {
                    continue;
                }
                JsonNode node = objectMapper.readTree(data);
                if (node.has("error") && !node.get("error").isNull()) {
                    throw new BizException(502, "模型返回错误: " + node.get("error").asText());
                }
                JsonNode choices = node.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode delta = choices.get(0).path("delta");
                    String reasoning = textOrNull(delta, "reasoning_content");
                    String content = textOrNull(delta, "content");
                    if (reasoning != null || content != null) {
                        onDelta.accept(new Delta(reasoning, content));
                    }
                }
                JsonNode usage = node.path("usage");
                if (onUsage != null && usage.isObject() && usage.size() > 0) {
                    Map<String, Object> usageMap =
                            objectMapper.convertValue(usage, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    onUsage.accept(usageMap);
                }
            }
        } catch (IOException e) {
            throw new BizException(502, "读取模型流失败: " + e.getMessage());
        }
    }

    private String readErrorBody(InputStream body) {
        try (InputStream in = body) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<unreadable>";
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isEmpty() ? null : text;
    }
}
