package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.SaveFileContentDTO;
import com.deepseek.harness.business.service.FileService;
import com.deepseek.harness.common.ApiResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文件编辑 REST API（编辑器页面的目录树浏览 / 读取 / 保存）。
 *
 * <p>所有接口都要求携带 root（工作区根目录绝对路径），且目标路径必须在 root 之内。
 * 注意：root 本身由客户端指定，默认不限定在会话工作区内（面向「用户主动打开任意文件夹」的场景），
 * 可用 {@code harness.file-roots} 收敛其范围；接口的安全边界由本地访问控制链承担。
 */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
@Slf4j
public class FileController {

    private final FileService fileService;
    private final ObjectMapper objectMapper;

    /** 列出目录下的直接子项（目录在前，均按名称排序）。dir 缺省为 root 本身。 */
    @GetMapping("/list")
    public ApiResult<Map<String, Object>> list(@RequestParam String root, @RequestParam(required = false) String dir) {
        return ApiResult.ok(fileService.list(root, dir));
    }

    /** 读取文本文件内容（UTF-8；二进制 / 超大文件会拒绝）。 */
    @GetMapping("/content")
    public ApiResult<Map<String, Object>> content(@RequestParam String root, @RequestParam String path) {
        return ApiResult.ok(fileService.read(root, path));
    }

    /**
     * 图片预览：返回图片文件的原始字节流（只读，不可编辑）。
     *
     * <p>仅允许图片扩展名白名单（png/jpg/jpeg/gif/webp/bmp/ico/avif）且大小 ≤ 20MB，
     * 路径约束与其余文件接口一致（必须位于 root 之内）。前端用 <img> 直接引用。
     */
    @GetMapping("/preview")
    public ResponseEntity<FileSystemResource> preview(@RequestParam String root, @RequestParam String path)
            throws IOException {
        Path file = fileService.resolvePreviewableImage(root, path);
        String ext = extOf(file.getFileName().toString());
        return ResponseEntity.ok()
                .contentType(mediaTypeFor(ext))
                .contentLength(Files.size(file))
                .body(new FileSystemResource(file));
    }

    private static String extOf(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(java.util.Locale.ROOT);
    }

    private static MediaType mediaTypeFor(String ext) {
        return switch (ext) {
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "bmp" -> MediaType.parseMediaType("image/bmp");
            case "ico" -> MediaType.parseMediaType("image/x-icon");
            case "avif" -> MediaType.parseMediaType("image/avif");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    /** 保存文本文件（UTF-8 覆盖写入）。 */
    @PutMapping("/content")
    public ApiResult<Map<String, Object>> save(@Valid @RequestBody SaveFileContentDTO dto) {
        return ApiResult.ok(fileService.save(dto.getRoot(), dto.getPath(), dto.getContent()));
    }

    /**
     * 上传文件/目录到工作区根目录内。
     *
     * <p>multipart 表单：root（工作区根目录绝对路径）、files（可多个文件 part）、
     * paths（JSON 数组字符串，与 files 顺序一一对应的相对路径）、
     * overwrite（是否覆盖同名文件，缺省 false）。已存在且未覆盖时返回 409。
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResult<Map<String, Object>> upload(
            @RequestParam String root,
            @RequestParam("files") MultipartFile[] files,
            @RequestParam(value = "paths", required = false) String pathsJson,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite) {
        List<String> paths = null;
        if (pathsJson != null && !pathsJson.isBlank()) {
            try {
                paths = objectMapper.readValue(pathsJson, new TypeReference<List<String>>() {});
            } catch (Exception e) {
                throw new IllegalArgumentException("paths 参数不是合法的 JSON 数组");
            }
        }
        return ApiResult.ok(fileService.upload(root, files, paths, overwrite));
    }
}
