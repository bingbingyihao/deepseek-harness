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

    /**
     * 识别请求的最大尝试次数（含首次）。
     *
     * <p>此前这里是「一枪打死」：与 {@code DeepSeekClient}（3 次尝试 + 响应头超时重试）不同，
     * 图片识别只要上游抖一下就整次失败——表现为「跑了二十秒左右就失败」。
     * 而失败里最常见的两类恰恰是可重试的：429 限流、502/503/504 网关抖动，
     * 以及连接被重置这类 IOException。
     *
     * <p>为什么定 2 次而不是 3 次：识别本身就要十几秒，用户对「等更久」的容忍度很低；
     * 失败即重试一次能覆盖绝大多数偶发抖动，再多就变成「等两分钟还是失败」。
     */
    private static final int MAX_ATTEMPTS = 2;

    /** 重试前的基础退避（毫秒）：第 n 次失败后等待 base * 2^(n-1)。 */
    private static final long RETRY_BASE_DELAY_MS = 1_000L;

    /** 这些状态码是「上游临时问题」，值得重试；400/401/403 这类重试必然同样失败。 */
    private static final Set<Integer> RETRYABLE_STATUS = Set.of(408, 429, 500, 502, 503, 504);

    /**
     * 发送给模型前允许的最长边（像素）。超过则等比缩小后再发送。
     *
     * <p>为什么需要它：多模态模型对<b>单图分辨率</b>有上限，且请求体是 base64 内联的，
     * 长边 4000px 的屏幕长图 base64 后就是几 MB——先超请求体限制（400/413），
     * 或者被模型直接拒绝。缩到 2048 对 OCR 与图表识别都还够用（绝大多数 VL 模型
     * 的内部输入分辨率也就在这个量级，再大是被上游缩小、白付带宽）。
     */
    private static final int MAX_SEND_EDGE_PX = 2048;

    /** JPEG 重编码质量：0.9 在 OCR 场景下与无损几乎无差，体积却能降一个量级。 */
    private static final float RESIZE_JPEG_QUALITY = 0.9f;

    /**
     * 允许解码的最大像素数（约 4000 万，相当于 8000x5000）。
     *
     * <p><b>为什么必须有这道闸</b>：{@code ImageIO.read} 会把整张图解码进内存
     * （每像素 4 字节）。一个 10MB 的 PNG 完全可能是「解压炸弹」——
     * 几十 KB 的文件声明的尺寸却是 50000x50000，解码要 10GB 堆。
     * 缩图只是优化，不能因为它把一个正常请求变成 OOM。
     *
     * <p>因此先用 {@code ImageReader} 读尺寸、判超限就<b>跳过缩图直接发原图</b>：
     * 让上游去拒绝它，比在这条链路上把进程拖垮划算。
     */
    private static final long MAX_DECODE_PIXELS = 40_000_000L;

    /**
     * data URL 内联体积上限（字符）：超过就只提示、不再重试也不再加图。
     *
     * <p>为什么要有它：图片是以 base64 内联在请求体里的，单张 10MB 的图 base64 后约 13MB。
     * 多数 OpenAI 兼容网关对请求体有 6~10MB 的限制，超限时返回 400/413 ——
     * 而这类失败<b>重试也不会好</b>，白白再等一轮。
     */
    private static final int MAX_INLINE_PAYLOAD_WARN_CHARS = 8 * 1024 * 1024;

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
                // 必须带 userId：无参的 active() 等价于 active(null)，它只匹配
                // user_id IS NULL 的历史全局行，于是「图片识别没单独填 Key 时回退到
                // 当前生效对话提供商」这条在多用户部署下基本必然取不到 —— 表现为
                // 明明配了对话 Key 却报「未配置图片识别的 API Key」。
                ModelProvider active = providerService.active(userId);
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
            // 过大的图片先等比缩小再发送：请求体是 base64 内联的（4 倍膨胀），
            // 超限时上游会以 400/413 拒绝——那类失败重试也没用，只能从源头避免
            payloads.add(shrinkIfNeeded(loadImage(image, kind, ctx, maxBytes, endpoint.allowRemote())));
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
     * 若图片过大，等比缩小后再发送；任何失败都返回原图。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>用户实际遇到的「图片识别二十秒左右就失败」，有一大类根因是<b>请求体过大</b>：
     * 图片以 base64 内联在 JSON 里，4 倍膨胀。一张 4MB 的截图 → 5.3MB 的 base64 →
     * 多数云端网关在 6~10MB 处直接返回 413/400。
     *
     * <p>缩到长边 ≤ {@link #MAX_SEND_EDGE_PX} 对 OCR 与图表识别几乎无损（VL 模型内部
     * 输入分辨率通常也在这一量级），却能把体积降一个数量级。
     *
     * <h2>为什么失败要静默回退原图</h2>
     *
     * <p>JDK 内置 ImageIO 不认识 webp/avif 等格式（读出来是 null）、也不认识某些
     * 扩展名的 bmp/tiff 变体。缩图只是「省钱省时间」的优化，<b>不能因为它失败而让
     * 本该能识别的图识别不了</b>。因此这条路径上的一切异常都被吞掉并返回原图。
     */
    private ImagePayload shrinkIfNeeded(ImagePayload payload) {
        String dataUrl = payload.dataUrl();
        int comma = dataUrl.indexOf(',');
        if (comma <= 0) {
            return payload;
        }
        String base64 = dataUrl.substring(comma + 1);
        // 已经足够小：不动它（避免无谓的重编码损失与耗时）
        if (base64.length() <= 2 * 1024 * 1024) {
            return payload;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(base64);
            // 先只读尺寸，不整图解码：解压炸弹（小文件声明巨大尺寸）在这里就会被拦下，
            // 而不是等到 ImageIO.read 把堆吃完
            int[] size = probeImageSize(raw);
            if (size == null) {
                // 格式不被 ImageIO 支持（webp / 部分 tiff 变体）：只能原样发送
                return payload;
            }
            int w = size[0];
            int h = size[1];
            int longest = Math.max(w, h);
            if (longest <= MAX_SEND_EDGE_PX) {
                // 尺寸本来就没超：体积大是内容复杂导致的，再缩就会伤 OCR，保持原图
                return payload;
            }
            if ((long) w * h > MAX_DECODE_PIXELS) {
                log.warn("图片 {} 尺寸过大（{}x{}，超过 {} 像素上限），跳过缩小直接按原图发送", payload.name(), w, h, MAX_DECODE_PIXELS);
                return payload;
            }
            java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(raw));
            if (image == null) {
                return payload;
            }
            double scale = (double) MAX_SEND_EDGE_PX / longest;
            int targetW = Math.max(1, (int) Math.round(w * scale));
            int targetH = Math.max(1, (int) Math.round(h * scale));
            java.awt.image.BufferedImage scaled = scaleImage(image, targetW, targetH);
            byte[] shrunk = encodeForSend(scaled);
            if (shrunk == null || shrunk.length >= raw.length) {
                return payload;
            }
            log.info(
                    "图片 {} 过大（{}x{}，{}KB），已缩小到 {}x{}（{}KB）后再发送",
                    payload.name(),
                    w,
                    h,
                    raw.length / 1024,
                    targetW,
                    targetH,
                    shrunk.length / 1024);
            return new ImagePayload(toDataUrl(shrunk, "image/jpeg"), payload.name(), shrunk.length);
        } catch (Exception e) {
            log.debug("缩小图片 {} 失败（忽略，按原图发送）: {}", payload.name(), e.getMessage());
            return payload;
        }
    }

    /**
     * 只读图片尺寸（不整图解码）；格式不支持或读取失败时返回 null。
     *
     * <p>用 {@code ImageReader} 而不是 {@code ImageIO.read}：后者会把整张图解码进内存，
     * 面对「小文件、巨大尺寸」的图片会直接把堆吃掉。缩图是优化，不值得为它冒 OOM 的险。
     */
    private int[] probeImageSize(byte[] raw) {
        try (javax.imageio.stream.ImageInputStream in =
                javax.imageio.ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(raw))) {
            if (in == null) {
                return null;
            }
            java.util.Iterator<javax.imageio.ImageReader> readers = javax.imageio.ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                return null;
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                return new int[] {reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 高质量等比缩放（双三次插值）。
     *
     * <p>用 {@code RenderingHints.VALUE_INTERPOLATION_BICUBIC} 而不是默认的双线性：
     * 双线性在文字截图缩小时会产生明显锯齿，直接影响 OCR 结果——这条链路的目的
     * 就是识别文字，缩图不能把字缩糊了。
     */
    private java.awt.image.BufferedImage scaleImage(java.awt.image.BufferedImage src, int targetW, int targetH) {
        java.awt.image.BufferedImage out =
                new java.awt.image.BufferedImage(targetW, targetH, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        try {
            // 白底：原图可能是带透明通道的 PNG，转 JPEG 后透明区会变黑，把白字吞掉
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, targetW, targetH);
            g.setRenderingHint(
                    java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, targetW, targetH, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** 把缩放后的图像编码为 JPEG 字节（失败返回 null，由调用方回退原图）。 */
    private byte[] encodeForSend(java.awt.image.BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageWriter writer =
                    javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(RESIZE_JPEG_QUALITY);
            try (javax.imageio.stream.ImageOutputStream ios = javax.imageio.ImageIO.createImageOutputStream(out)) {
                writer.setOutput(ios);
                writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
            } finally {
                writer.dispose();
            }
            return out.toByteArray();
        } catch (Exception e) {
            log.debug("编码缩小后的图片失败（忽略）: {}", e.getMessage());
            return null;
        }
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
     * 调用 OpenAI 兼容多模态接口（非流式），带有限次重试。
     *
     * <p>识别属于「拿到结果就用」的场景，非流式实现更简单也更稳（无需处理增量拼接），
     * 超时由配置项 timeout_seconds 控制。
     *
     * <h2>为什么必须重试</h2>
     *
     * <p>用户实际遇到的「跑了二十秒左右就失败」绝大多数不是超时，而是上游临时失败：
     * 429 限流、502/504 网关抖动、连接被重置。对话侧有 {@code DeepSeekClient} 的
     * 3 次尝试兜着，图片识别此前没有——一次抖动就等于整次识别失败。
     * 这里补上与对话侧同口径的有限重试，只对「重试有意义」的失败生效。
     */
    private String callModel(
            Endpoint endpoint, List<ImagePayload> payloads, String prompt, Map<String, Object> usageOut) {
        List<Map<String, Object>> contentParts = new ArrayList<>();
        contentParts.add(Map.of("type", "text", "text", prompt));
        long inlineChars = 0;
        for (ImagePayload payload : payloads) {
            contentParts.add(Map.of("type", "image_url", "image_url", Map.of("url", payload.dataUrl())));
            if (payload.dataUrl() != null) {
                inlineChars += payload.dataUrl().length();
            }
        }
        if (inlineChars > MAX_INLINE_PAYLOAD_WARN_CHARS) {
            // 只告警不阻断：部分自建端点（Ollama 等）没有体积限制，拦下反而误伤
            log.warn("图片识别请求体的内联图片约 {} MB，多数云端网关会在 6~10MB 处拒绝；若失败请调小「设置-图片识别」里的单张图片大小上限", inlineChars / 1024 / 1024);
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

        HttpResponse<String> response = sendWithRetry(endpoint, request);
        if (response.statusCode() != 200) {
            String detail = extractErrorMessage(response.body());
            log.error(
                    "图片识别调用失败: model={}, url={}, status={}, body={}",
                    endpoint.model(),
                    endpoint.baseUrl(),
                    response.statusCode(),
                    abbreviate(response.body()));
            // 错误文案里带上 HTTP 状态码与模型名：此前只有状态码，定位不到「是哪家模型拒的」
            throw new BizException(
                    502, "图片识别失败（HTTP " + response.statusCode() + "，模型 " + endpoint.model() + "）" + detail);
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
     * 发送请求并在「可重试的失败」上再试一次。
     *
     * <p><b>重试判据</b>（只有这两类）：
     * <ul>
     *   <li>HTTP 状态码 ∈ {@link #RETRYABLE_STATUS}（408/429/5xx 网关抖动）；</li>
     *   <li>抛出 {@link IOException}（连接被重置/超时/上游挂断）——最后一次仍失败则按原样
     *       包装成 502 抛出，错误文案与改造前保持一致（调用方与既有测试依赖它）。</li>
     * </ul>
     *
     * <p><b>不重试的两类</b>，因为它们重试必然同样失败、只会让用户多等一轮：
     * <ul>
     *   <li>4xx（401/403/400）：Key 错、模型名错、请求体过大；</li>
     *   <li>业务校验异常（SSRF 拦截、配置缺失）：本来就在发请求之前抛出，不会走到这里。</li>
     * </ul>
     *
     * <p>中断（{@link InterruptedException}）立即退出并保留中断位——重试会把
     * 「用户点了停止」变成「还要再等一轮」。
     */
    private HttpResponse<String> sendWithRetry(Endpoint endpoint, HttpRequest request) {
        IOException lastIo = null;
        HttpResponse<String> lastResponse = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> response =
                        httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                // 成功，或「重试也不会好」的状态：直接返回给调用方按原逻辑处理
                if (status == 200 || !RETRYABLE_STATUS.contains(status) || attempt == MAX_ATTEMPTS) {
                    return response;
                }
                lastResponse = response;
                log.warn(
                        "图片识别返回 HTTP {}（第 {}/{} 次尝试），{} 后重试: model={}, url={}",
                        status,
                        attempt,
                        MAX_ATTEMPTS,
                        backoffMs(attempt) + "ms",
                        endpoint.model(),
                        endpoint.baseUrl());
            } catch (InterruptedException e) {
                // 保留中断位后交回上层：上层会包装成「图片识别请求被中断」
                Thread.currentThread().interrupt();
                throw new BizException(502, "图片识别请求被中断");
            } catch (IOException e) {
                lastIo = e;
                // 本轮是「连不上/被挂断」，上一次那个 HTTP 响应已经不是最新状态了：
                // 清掉它，让最终结论报真实的 IO 失败（否则会报一个过期的状态码误导排查）
                lastResponse = null;
                if (attempt == MAX_ATTEMPTS) {
                    break;
                }
                log.warn(
                        "调用图片识别模型失败（第 {}/{} 次尝试），{} 后重试: {}",
                        attempt,
                        MAX_ATTEMPTS,
                        backoffMs(attempt) + "ms",
                        e.getMessage());
            }
            sleepQuietly(backoffMs(attempt));
        }
        if (lastResponse != null) {
            return lastResponse;
        }
        throw new BizException(
                502, "调用图片识别模型失败（" + endpoint.baseUrl() + "）: " + (lastIo == null ? "未知错误" : lastIo.getMessage()));
    }

    /** 第 n 次失败后的退避毫秒数（指数退避，封顶 5s）。 */
    private long backoffMs(int attempt) {
        return Math.min(RETRY_BASE_DELAY_MS * (1L << Math.max(attempt - 1, 0)), 5_000L);
    }

    /**
     * 静默退避等待。
     *
     * <p>被中断时<b>立即返回并保留中断位</b>：这里的等待只是重试节奏，
     * 不该把「用户已停止」拖成「还要再等 2 秒」。
     */
    private void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
