package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.service.ObjectStorageService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 附件 REST API（上传到对象存储 S3 兼容存储，并把文件名/链接交给模型自行使用）。
 */
@RestController
@RequestMapping("/api/v1/attachments")
@RequiredArgsConstructor
@Slf4j
public class AttachmentController {

    /**
     * 允许「内联」返回给浏览器的 MIME 白名单：仅位图类图片。
     *
     * <p>其余一律强制 {@code application/octet-stream} + {@code Content-Disposition: attachment}。
     * 原因见 {@link #download} 的注释：对象的 Content-Type 由<b>上传方</b>决定，不可信。
     */
    private static final Set<String> INLINE_SAFE_TYPES =
            Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp", "image/avif", "image/x-icon");

    private final ObjectStorageService objectStorageService;

    /** 上传附件到对象存储。 */
    @PostMapping
    public ApiResult<Map<String, Object>> upload(
            @RequestPart("file") MultipartFile file,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(objectStorageService.uploadAttachment(file, userId));
    }

    /**
     * 下载附件（{@code public_base} 未配置时走后端代理下载）。
     *
     * <p>key 含斜杠，使用 {@code {*key}} 捕获剩余路径（PathPattern）。
     *
     * <p><b>Content-Type 不可信，必须按白名单收敛</b>：该值来自上传时的
     * {@code MultipartFile#getContentType()}（客户端可控），原样存进对象存储元数据后又在此原样回传。
     * 若直接透传，上传一个 .html（浏览器给的 {@code text/html}）再打开其下载地址，
     * 浏览器会在<b>与应用同源</b>的上下文里渲染并执行脚本——脚本随即可以携带同源 Cookie 调用
     * {@code /api/v1/**}（改配置、绑服务器、经 run_command 执行命令），是一条完整的权限提升链。
     *
     * <p>因此：非图片白名单一律 {@code application/octet-stream} + {@code attachment} 强制下载，
     * 并统一加 {@code X-Content-Type-Options: nosniff} 阻止浏览器猜测类型。
     */
    @GetMapping("/{*key}")
    public ResponseEntity<InputStreamResource> download(@PathVariable("key") String key) {
        ObjectStorageService.ObjectRef ref = objectStorageService.open(key);
        String declared =
                ref.contentType() == null ? "" : ref.contentType().split(";")[0].trim();
        String normalized = declared.toLowerCase(Locale.ROOT);
        boolean inlineSafe = INLINE_SAFE_TYPES.contains(normalized);
        MediaType mediaType;
        if (inlineSafe) {
            try {
                mediaType = MediaType.parseMediaType(declared);
            } catch (Exception e) {
                mediaType = MediaType.APPLICATION_OCTET_STREAM;
            }
        } else {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(ref.size())
                .header("X-Content-Type-Options", "nosniff");
        if (!inlineSafe) {
            // 强制下载：即便类型被识别成 text/html，也不会在应用源下渲染
            builder.header(HttpHeaders.CONTENT_DISPOSITION, "attachment");
        }
        return builder.body(new InputStreamResource(ref.inputStream()));
    }
}
