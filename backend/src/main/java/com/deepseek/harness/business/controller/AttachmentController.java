package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.service.ObjectStorageService;
import com.deepseek.harness.common.ApiResult;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

    private final ObjectStorageService objectStorageService;

    /** 上传附件到对象存储。 */
    @PostMapping
    public ApiResult<Map<String, Object>> upload(@RequestPart("file") MultipartFile file) {
        return ApiResult.ok(objectStorageService.uploadAttachment(file));
    }

    /**
     * 下载附件（{@code public_base} 未配置时走后端代理下载）。
     *
     * <p>key 含斜杠，使用 {@code {*key}} 捕获剩余路径（PathPattern）。
     */
    @GetMapping("/{*key}")
    public ResponseEntity<InputStreamResource> download(@PathVariable("key") String key) {
        ObjectStorageService.ObjectRef ref = objectStorageService.open(key);
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(ref.contentType());
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        return ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(ref.size())
                .body(new InputStreamResource(ref.inputStream()));
    }
}
