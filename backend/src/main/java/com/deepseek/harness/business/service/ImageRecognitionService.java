package com.deepseek.harness.business.service;

import com.deepseek.harness.business.config.DeepSeekProperties;
import com.deepseek.harness.business.config.HarnessProperties;
import com.deepseek.harness.business.pojo.entity.ModelProvider;
import com.deepseek.harness.business.pojo.entity.VisionConfig;
import com.deepseek.harness.business.tool.ToolContext;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.common.InsecureTls;
import com.deepseek.harness.common.PublicHostGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 图片识别服务：把图片交给 OpenAI 兼容的多模态模型（默认通义千问 VL）识别并返回文本结果。
 *
 * <p>与对话模型解耦：使用「设置-图片识别」中独立配置的端点，未单独配置 API Key 时回退到
 * 「设置-模型」当前生效提供商，再回退环境变量 DEEPSEEK_API_KEY，便于「DeepSeek 对话 +
 * 千问 VL 识图」的组合。
 *
 * <p>图片统一转换为 base64 data URL 后随请求体发送（各厂商兼容性最好）：
 * <ul>
 *   <li>工作区内图片：相对路径，经 {@link ToolContext#resolve} 校验，不可越出工作区；
 *   <li>对象存储附件：附件 key，经对象存储读取（不暴露本机任意路径）；
 *   <li>公网图片：仅在开启「允许公网 URL」时可用，并做内网/回环地址拦截（防 SSRF）；
 *   <li>data URL：前端粘贴图片时直接透传。
 * </ul>
 * 单张大小与单次数量分别由配置项 max_image_mb / max_images 限制。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImageRecognitionService {

    /** 允许识别的图片 MIME 白名单（小写）。 */
    private static final Set<String> IMAGE_MIME =
            Set.of("image/png", "image/jpeg", "image/jpg", "image/gif", "image/webp", "image/bmp", "image/tiff");

    /** 扩展名 → MIME（附件与工作区文件按扩展名兜底推断）。 */
    private static final Map<String, String> EXT_MIME = Map.of(
            "png", "image/png",
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "gif", "image/gif",
            "webp", "image/webp",
            "bmp", "image/bmp",
            "tif", "image/tiff",
            "tiff", "image/tiff");

    /** 默认识别提示词：图文混排时先完整转写文字，再给结构化描述。 */
    public static final String DEFAULT_PROMPT = "请识别这张图片并输出中文结果：\n"
            + "1) 若图中包含文字，请完整、准确地转写全部文字（保留原有的分段/列表/表格结构）；\n"
            + "2) 若为界面截图、图表或照片，请说明其内容、关键元素与可能的结论；\n"
            + "3) 不要臆测图中不存在的信息。";

    /** data URL 前缀过长时的保护（防止畸形输入塞爆内存）。 */
    private static final int MAX_DATA_URL_CHARS = 64 * 1024 * 1024;

    private final ObjectMapper objectMapper;
    private final VisionConfigService visionConfigService;
    private final ProviderService providerService;
    private final ObjectStorageService objectStorageService;
    private final DeepSeekProperties props;
    private final HarnessProperties harnessProperties;

    /**
     * 下载远程图片/访问识别端点用的 HTTP 客户端。
     *
     * <p><b>{@code followRedirects(NEVER)} 是 SSRF 防护的一部分，不可改动</b>：
     * 请求前用 {@link PublicHostGuard#assertPublicHost} 校验的是「首个 URL 的主机」，
     * 若允许跟随重定向，一个公网域名只要返回 302 指向 {@code http://169.254.169.254/}
     * 就能绕过那次校验拿回内网内容。校验与真实连接本就是两次 DNS 解析（存在固有时间窗），
     * 因此更不能额外打开重定向这条绕行通道。
     */
    /**
     * 图片识别用的 HttpClient，在 {@link #initHttpClient()} 中初始化。
     *
     * <p>不用 final 字段直接赋值：它需要读取注入进来的配置（是否跳过证书校验），
     * 而字段初始化阶段 {@code harnessProperties} 还没赋值。
     *
     * <p>{@code followRedirects(NEVER)} 是 SSRF 防护的一部分，不可改动（见上方注释）。
     */
    private HttpClient httpClient;

    /**
     * 初始化用于图片识别的 HttpClient。
     *
     * <p>与模型 API 共用同一个开关 {@code HARNESS_LLM_INSECURE_SKIP_VERIFY}：
     * 内网 VL 模型同样常见自签证书 / IP 直连，证书报错方式也一模一样
     * （{@code No subject alternative names matching IP address ... found}）。
     *
     * <p>{@code followRedirects(NEVER)} 是 SSRF 防护的一部分，不可改动 ——
     * 详见上方字段注释。
     */
    @PostConstruct
    void initHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (harnessProperties != null && harnessProperties.isLlmInsecureSkipVerify()) {
            InsecureTls.applyTrustAll(builder, "图片识别");
        }
        this.httpClient = builder.build();
    }

    /** 一次图片识别使用的端点与限额（由配置解析得到）。 */
    public record Endpoint(
            String baseUrl,
            String apiKey,
            String model,
            int timeoutSeconds,
            int maxImageMb,
            int maxImages,
            boolean allowRemote,
            String extraPrompt) {}

    /** 识别结果：正文 + 模型名 + 图片数 + 耗时 + usage（用于工具卡展示）。 */
    public record Recognition(String text, String model, int imageCount, long elapsedMs, Map<String, Object> usage) {}

    /** 一张已解析好的图片：data URL 与元信息。 */
    private record ImagePayload(String dataUrl, String name, long bytes) {}

    /** 是否已启用且具备可用配置（是否把 recognize_image 工具下发给模型）。 */
    public boolean isUsable(Long userId) {
        return visionConfigService.isUsable(userId);
    }

    /**
     * 解析本次识别使用的端点。
     *
     * <p>apiKey 逐级回退：图片识别配置 → 当前生效对话提供商 → yml / 环境变量。
     */
    public Endpoint resolveEndpoint(Long userId) {
        VisionConfig config = visionConfigService.load(userId);
        String baseUrl =
                StringUtils.hasText(config.getBaseUrl()) ? config.getBaseUrl().trim() : "";
        if (!StringUtils.hasText(baseUrl)) {
            throw new BizException(400, "未配置图片识别接口地址：请在「设置-图片识别」中填写并启用");
        }
        String model =
                StringUtils.hasText(config.getModel()) ? config.getModel().trim() : "";
        if (!StringUtils.hasText(model)) {
            throw new BizException(400, "未配置图片识别模型名：请在「设置-图片识别」中填写（如 qwen-vl-max）");
        }
        String apiKey =
                StringUtils.hasText(config.getApiKey()) ? config.getApiKey().trim() : null;
        if (apiKey == null) {
            try {
                ModelProvider active = providerService.active();
                if (active != null && StringUtils.hasText(active.getApiKey())) {
                    apiKey = active.getApiKey().trim();
                }
            } catch (Exception e) {
                // 模型表不可用时忽略，继续回退环境变量
                log.debug("读取当前生效提供商失败（忽略）: {}", e.getMessage());
            }
        }
        if (apiKey == null && StringUtils.hasText(props.getApiKey())) {
            apiKey = props.getApiKey().trim();
        }
        int maxImageMb = config.getMaxImageMb() == null || config.getMaxImageMb() <= 0 ? 10 : config.getMaxImageMb();
        int maxImages = config.getMaxImages() == null || config.getMaxImages() <= 0 ? 6 : config.getMaxImages();
        int timeout = config.getTimeoutSeconds() == null || config.getTimeoutSeconds() <= 0
                ? 120
                : config.getTimeoutSeconds();
        boolean allowRemote = config.getAllowRemote() != null && config.getAllowRemote() == 1;
        return new Endpoint(
                baseUrl, apiKey, model, timeout, maxImageMb, maxImages, allowRemote, config.getExtraPrompt());
    }

    /**
     * 识别一组图片。
     *
     * @param images 图片来源标识（工作区相对路径 / 附件 key / 公网 URL / data URL）
     * @param prompt 识别要求；留空时使用 {@link #DEFAULT_PROMPT}
     * @param kind   来源类型提示：auto（缺省，自动识别）/ path / attachment / url
     * @param ctx    工具上下文（提供工作区根目录，可为 null 表示无工作区）
     */
    public Recognition recognize(List<String> images, String prompt, String kind, ToolContext ctx) {
        // ctx 可能为 null（内部链路/单测）：此时 userId 为 null = 不过滤。
        // 图片识别配置按用户隔离后，这里必须把发起人带下去，否则会读到别人的配置。
        Long userId = ctx == null ? null : ctx.userId();
        Endpoint endpoint = resolveEndpoint(userId);
        if (endpoint.apiKey() == null || endpoint.apiKey().isBlank()) {
            throw new BizException(400, "未配置图片识别的 API Key：请在「设置-图片识别」中填写，或在「设置-模型」中为当前生效提供商配置 Key");
        }
        if (images == null || images.isEmpty()) {
            throw new BizException(400, "请至少提供一张图片");
        }
        if (images.size() > endpoint.maxImages()) {
            throw new BizException(400, "一次最多识别 " + endpoint.maxImages() + " 张图片（当前 " + images.size() + " 张）");
        }

        long maxBytes = (long) endpoint.maxImageMb() * 1024 * 1024;
        List<ImagePayload> payloads = new ArrayList<>(images.size());
        for (String image : images) {
            payloads.add(loadImage(image, kind, ctx, maxBytes, endpoint.allowRemote()));
        }

        String effectivePrompt = StringUtils.hasText(prompt) ? prompt.trim() : DEFAULT_PROMPT;
        if (StringUtils.hasText(endpoint.extraPrompt())) {
            effectivePrompt =
                    effectivePrompt + "\n\n附加要求：\n" + endpoint.extraPrompt().trim();
        }

        long start = System.currentTimeMillis();
        Map<String, Object> usage = new LinkedHashMap<>();
        String text = callModel(endpoint, payloads, effectivePrompt, usage);
        long elapsed = System.currentTimeMillis() - start;
        log.info(
                "图片识别完成：模型={}，图片 {} 张，耗时 {}ms，结果 {} 字",
                endpoint.model(),
                payloads.size(),
                elapsed,
                text == null ? 0 : text.length());
        return new Recognition(text, endpoint.model(), payloads.size(), elapsed, usage);
    }

    // ---------------- 图片解析 ----------------

    /** 解析单张图片为 data URL，并校验类型与大小。 */
    private ImagePayload loadImage(String source, String kind, ToolContext ctx, long maxBytes, boolean allowRemote) {
        if (source == null || source.isBlank()) {
            throw new BizException(400, "图片来源不能为空");
        }
        String raw = source.trim();
        if (raw.length() > MAX_DATA_URL_CHARS) {
            throw new BizException(400, "图片来源字符串过长，已拒绝处理");
        }
        String sourceKind = normalizeKind(kind, raw);
        return switch (sourceKind) {
            case "data" -> fromDataUrl(raw, maxBytes);
            case "url" -> fromRemoteUrl(raw, maxBytes, allowRemote);
            case "attachment" -> fromAttachment(raw, maxBytes);
            default -> fromWorkspacePath(raw, ctx, maxBytes);
        };
    }

    /**
     * 判定来源类型：显式 kind 优先，缺省按内容自动识别。
     *
     * <p>自动识别顺序：data URL → http(s) URL → 工作区内存在的文件 → 附件 key。
     */
    private String normalizeKind(String kind, String raw) {
        String normalized = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!normalized.isEmpty() && !"auto".equals(normalized)) {
            return switch (normalized) {
                case "path", "file", "workspace" -> "path";
                case "attachment", "key", "oss" -> "attachment";
                case "url", "remote" -> "url";
                case "data", "data_url", "dataurl" -> "data";
                default -> throw new BizException(
                        400, "不支持的图片来源类型: " + kind + "（可用 path / attachment / url / data / auto）");
            };
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:image/")) {
            return "data";
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return "url";
        }
        return "path";
    }

    /** data URL（data:image/png;base64,…）直接透传。 */
    private ImagePayload fromDataUrl(String raw, long maxBytes) {
        int comma = raw.indexOf(',');
        if (comma <= 0) {
            throw new BizException(400, "data URL 格式不正确，应为 data:image/png;base64,…");
        }
        String header = raw.substring(0, comma).toLowerCase(Locale.ROOT);
        String mime = header.substring("data:".length()).split(";")[0].trim();
        requireImageMime(mime, "data URL");
        String base64 = raw.substring(comma + 1).trim();
        long bytes;
        try {
            bytes = Base64.getDecoder().decode(base64).length;
        } catch (IllegalArgumentException e) {
            throw new BizException(400, "data URL 的 base64 内容无法解码");
        }
        requireSize(bytes, maxBytes, "data URL");
        return new ImagePayload("data:" + mime + ";base64," + base64, "data-url", bytes);
    }

    /** 工作区内图片按相对路径读取（越界由 ToolContext 拒绝）。 */
    private ImagePayload fromWorkspacePath(String raw, ToolContext ctx, long maxBytes) {
        if (ctx == null || ctx.root() == null) {
            throw new BizException(400, "当前会话未绑定工作区目录，无法按路径读取图片；可改用附件 key（先上传附件）或公网 URL");
        }
        Path file;
        try {
            file = ctx.resolve(raw);
        } catch (RuntimeException e) {
            throw new BizException(400, e.getMessage());
        }
        if (!Files.isRegularFile(file)) {
            throw new BizException(400, "图片文件不存在或不可读: " + raw);
        }
        try {
            long size = Files.size(file);
            requireSize(size, maxBytes, raw);
            String mime = mimeOfFile(file);
            requireImageMime(mime, raw);
            byte[] bytes = Files.readAllBytes(file);
            return new ImagePayload(toDataUrl(bytes, mime), file.getFileName().toString(), size);
        } catch (IOException e) {
            throw new BizException(500, "读取图片文件失败: " + e.getMessage());
        }
    }

    /** 对象存储附件按 key 读取（复用附件上传通道，不暴露本机路径）。 */
    private ImagePayload fromAttachment(String key, long maxBytes) {
        // 附件 key 兼容几种写法：纯 key、后端代理地址 /api/v1/attachments/{key} 或完整绝对地址
        String normalizedKey = normalizeAttachmentKey(key);
        ObjectStorageService.ObjectRef ref;
        try {
            ref = objectStorageService.open(normalizedKey);
        } catch (Exception e) {
            throw new BizException(400, "读取附件失败: " + e.getMessage());
        }
        try (InputStream in = ref.inputStream()) {
            long size = ref.size();
            requireSize(size, maxBytes, normalizedKey);
            String mime = ref.contentType();
            if (!StringUtils.hasText(mime) || "application/octet-stream".equalsIgnoreCase(mime)) {
                mime = EXT_MIME.getOrDefault(extensionOf(normalizedKey), "");
            }
            requireImageMime(mime, normalizedKey);
            byte[] bytes = readFully(in, maxBytes, normalizedKey);
            return new ImagePayload(toDataUrl(bytes, mime), normalizedKey, bytes.length);
        } catch (IOException e) {
            throw new BizException(500, "读取附件失败: " + e.getMessage());
        }
    }

    /** 公网图片：仅开启「允许公网 URL」时可用，并拦截内网/回环地址（防 SSRF）。 */
    private ImagePayload fromRemoteUrl(String raw, long maxBytes, boolean allowRemote) {
        if (!allowRemote) {
            throw new BizException(400, "未开启「允许识别公网图片 URL」：请在「设置-图片识别」中开启，或改用工作区路径/附件");
        }
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (Exception e) {
            throw new BizException(400, "图片 URL 格式不正确: " + raw);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new BizException(400, "仅支持 http/https 的图片 URL");
        }
        // SSRF 防护：拒绝内网/回环/保留地址（与 MCP HTTP 传输复用同一实现，见 PublicHostGuard）
        PublicHostGuard.assertPublicHost(uri, "图片 URL");
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "deepseek-harness-vision")
                    .GET()
                    .build();
        } catch (Exception e) {
            throw new BizException(400, "构建图片下载请求失败: " + e.getMessage());
        }
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(502, "下载图片被中断");
        } catch (IOException e) {
            throw new BizException(502, "下载图片失败: " + e.getMessage());
        }
        if (response.statusCode() != 200) {
            closeQuietly(response.body());
            throw new BizException(502, "下载图片失败（HTTP " + response.statusCode() + "）");
        }
        try (InputStream in = response.body()) {
            String mime = response.headers()
                    .firstValue("Content-Type")
                    .map(v -> v.split(";")[0].trim().toLowerCase(Locale.ROOT))
                    .orElse("");
            if (!StringUtils.hasText(mime) || "application/octet-stream".equals(mime)) {
                mime = EXT_MIME.getOrDefault(extensionOf(uri.getPath() == null ? "" : uri.getPath()), "");
            }
            requireImageMime(mime, raw);
            byte[] bytes = readFully(in, maxBytes, raw);
            return new ImagePayload(toDataUrl(bytes, mime), uri.getPath() == null ? raw : uri.getPath(), bytes.length);
        } catch (IOException e) {
            throw new BizException(502, "读取图片内容失败: " + e.getMessage());
        }
    }

    private void requireSize(long bytes, long maxBytes, String label) {
        if (bytes <= 0) {
            throw new BizException(400, "图片内容为空: " + label);
        }
        if (bytes > maxBytes) {
            throw new BizException(
                    400, "图片过大（" + humanSize(bytes) + "），当前上限 " + humanSize(maxBytes) + "（可在「设置-图片识别」中调整）");
        }
    }

    private void requireImageMime(String mime, String label) {
        if (!StringUtils.hasText(mime) || !IMAGE_MIME.contains(mime.toLowerCase(Locale.ROOT))) {
            throw new BizException(
                    400,
                    "不支持的图片格式（" + (StringUtils.hasText(mime) ? mime : "未知") + "）: " + label
                            + "；仅支持 png/jpg/gif/webp/bmp/tiff");
        }
    }

    private String mimeOfFile(Path file) {
        String name = file.getFileName().toString();
        return EXT_MIME.getOrDefault(extensionOf(name), "");
    }

    private String extensionOf(String name) {
        int idx = name.lastIndexOf('.');
        return idx < 0 ? "" : name.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    private String toDataUrl(byte[] bytes, String mime) {
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }
    /**
     * 附件 key 归一化：允许直接粘贴附件返回的代理地址或绝对地址。
     *
     * <p>如 {@code /api/v1/attachments/attachments/202601/x.png} 与
     * {@code http://127.0.0.1:8080/api/v1/attachments/attachments/202601/x.png}
     * 都归一为 {@code attachments/202601/x.png}，省去用户手工裁剪。
     */
    private String normalizeAttachmentKey(String key) {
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

    /** 读取输入流但不超过 maxBytes（超限立即报错，避免把超大对象读进内存）。 */
    private byte[] readFully(InputStream in, long maxBytes, String label) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BizException(400, "图片过大（超过 " + humanSize(maxBytes) + "）: " + label + "（可在「设置-图片识别」中调整）");
            }
            out.write(buffer, 0, read);
        }
        if (total == 0) {
            throw new BizException(400, "图片内容为空: " + label);
        }
        return out.toByteArray();
    }

    private String humanSize(long bytes) {
        if (bytes >= 1024 * 1024) {
            return String.format("%.1fMB", bytes / 1024.0 / 1024.0);
        }
        return String.format("%.0fKB", Math.max(bytes / 1024.0, 1));
    }

    private void closeQuietly(InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // 关闭失败不影响错误处理
        }
    }

    // ---------------- 模型调用 ----------------

    /**
     * 调用 OpenAI 兼容多模态接口（非流式）。
     *
     * <p>识别属于「拿到结果就用」的场景，非流式实现更简单也更稳（无需处理增量拼接），
     * 超时由配置项 timeout_seconds 控制。
     */
    private String callModel(
            Endpoint endpoint, List<ImagePayload> payloads, String prompt, Map<String, Object> usageOut) {
        List<Map<String, Object>> contentParts = new ArrayList<>();
        contentParts.add(Map.of("type", "text", "text", prompt));
        for (ImagePayload payload : payloads) {
            contentParts.add(Map.of("type", "image_url", "image_url", Map.of("url", payload.dataUrl())));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", endpoint.model());
        body.put("messages", List.of(Map.of("role", "user", "content", contentParts)));
        body.put("stream", false);

        HttpRequest request;
        try {
            String json = objectMapper.writeValueAsString(body);
            String url = normalizedBaseUrl(endpoint.baseUrl()) + "/chat/completions";
            // SSRF 防护：端点地址来自「设置-图片识别」的用户输入，且在运行期可被修改，
            // 因此每次调用前校验而非只在构造/保存时校验（与 MCP HTTP 传输思路一致）。
            assertAllowedEndpoint(url);
            request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(endpoint.timeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + endpoint.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
        } catch (BizException e) {
            // 地址校验（SSRF）等业务异常必须原样抛出：若被下面的宽泛 catch 包装成 500，
            // 「用户填错地址」会被误报为「服务端故障」，前端提示与排查方向都会跑偏。
            throw e;
        } catch (Exception e) {
            throw new BizException(500, "构建图片识别请求失败: " + e.getMessage());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(502, "图片识别请求被中断");
        } catch (IOException e) {
            throw new BizException(502, "调用图片识别模型失败（" + endpoint.baseUrl() + "）: " + e.getMessage());
        }

        if (response.statusCode() != 200) {
            String detail = extractErrorMessage(response.body());
            log.error(
                    "图片识别调用失败: url={}, status={}, body={}",
                    endpoint.baseUrl(),
                    response.statusCode(),
                    abbreviate(response.body()));
            throw new BizException(502, "图片识别失败（HTTP " + response.statusCode() + "）" + detail);
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(response.body());
        } catch (Exception e) {
            throw new BizException(502, "图片识别返回内容无法解析: " + e.getMessage());
        }
        JsonNode error = root.path("error");
        if (error.isObject() && !error.isMissingNode()) {
            throw new BizException(502, "图片识别返回错误: " + error.path("message").asText(error.toString()));
        }
        JsonNode usage = root.path("usage");
        if (usage.isObject()) {
            usageOut.putAll(objectMapper.convertValue(usage, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new BizException(502, "图片识别未返回结果（choices 为空）");
        }
        JsonNode content = choices.get(0).path("message").path("content");
        String text = contentToText(content);
        if (!StringUtils.hasText(text)) {
            throw new BizException(502, "图片识别返回了空结果，请重试或更换图片");
        }
        return text.trim();
    }

    /** 兼容 content 为字符串或分片数组（部分厂商返回 [{type:text,text:…}]）两种形式。 */
    private String contentToText(JsonNode content) {
        if (content == null || content.isMissingNode() || content.isNull()) {
            return "";
        }
        if (content.isTextual()) {
            return content.asText();
        }
        if (content.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : content) {
                String text = part.path("text").asText("");
                if (!text.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        return content.asText("");
    }

    /** 从错误响应体中提取可读的错误信息（解析失败时返回空串）。 */
    private String extractErrorMessage(String body) {
        if (!StringUtils.hasText(body)) {
            return "";
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode error = root.path("error");
            String message = error.isObject() ? error.path("message").asText("") : "";
            if (!StringUtils.hasText(message)) {
                message = root.path("message").asText("");
            }
            return StringUtils.hasText(message) ? "：" + abbreviate(message) : "";
        } catch (Exception e) {
            return "：" + abbreviate(body);
        }
    }
    /**
     * 图片识别端点地址校验（SSRF 防护）。
     *
     * <p>此前的缺口：{@code baseUrl} 由用户在「设置-图片识别」中填写，直接用于出站请求而未做任何
     * 主机校验，成为服务端 SSRF 出口（可探测内网端口 / 访问内网 HTTP 服务）。此处与 MCP HTTP 传输
     * 复用同一套内网判定（{@link PublicHostGuard}），并支持 {@code harness.vision-allowed-hosts}
     * 白名单——本机自建 Ollama 等 OpenAI 兼容端点是常见用法，默认放行 localhost/127.0.0.1/::1，
     * 确需访问其他内网地址时由用户显式声明。
     */
    private void assertAllowedEndpoint(String rawUrl) {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (Exception e) {
            throw new BizException(400, "图片识别接口地址格式不正确: " + rawUrl);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new BizException(400, "图片识别接口地址仅支持 http/https: " + rawUrl);
        }
        String host = uri.getHost();
        if (!StringUtils.hasText(host)) {
            throw new BizException(400, "图片识别接口地址缺少主机名: " + rawUrl);
        }
        for (String allowed : harnessProperties.getVisionAllowedHosts()) {
            if (allowed != null && allowed.trim().equalsIgnoreCase(host)) {
                return;
            }
        }
        PublicHostGuard.assertPublicHost(uri, "图片识别接口地址");
    }

    /** 去除 baseUrl 末尾斜杠，兼容用户填 https://xxx/v1/ 的写法。 */
    private String normalizedBaseUrl(String baseUrl) {
        String value = baseUrl.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String single = text.replace('\n', ' ').trim();
        return single.length() <= 300 ? single : single.substring(0, 300) + "…";
    }
}
