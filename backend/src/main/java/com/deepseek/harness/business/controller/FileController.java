package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.SaveFileContentDTO;
import com.deepseek.harness.business.service.FileService;
import com.deepseek.harness.business.service.WorkspaceExportService;
import com.deepseek.harness.common.ApiResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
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
 * 文件编辑 REST API（编辑器页面的目录树浏览 / 读取 / 保存 / 导出下载）。
 *
 * <p>所有接口（含 {@code /export} 导出）都要求携带 root（工作区根目录绝对路径），且目标路径必须在 root 之内。
 * 注意：root 本身由客户端指定，默认不限定在会话工作区内（面向「用户主动打开任意文件夹」的场景），
 * 可用 {@code harness.file-roots} 收敛其范围；接口的安全边界由本地访问控制链承担。
 */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
@Slf4j
public class FileController {

    private final FileService fileService;

    private final WorkspaceExportService exportService;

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
     * 导出（下载）工作区目录为 ZIP 压缩包。
     *
     * <p>只读出口：用于把工作区里的工作成果打包带回本地。源目录的边界校验与其余文件接口
     * 完全一致（必须位于 root 之内，且同样防越界与符号链接逃逸），不会成为更宽松的旁路。
     *
     * <p>{@code dir} 缺省导出整个 root；超限（文件数 / 总体积）时在写包之前就以 400 拒绝，
     * 保证「要么拿到完整包、要么拿到明确错误」，不会返回半截的坏包。
     */
    @GetMapping("/export")
    public void export(
            @RequestParam String root,
            @RequestParam(required = false) String dir,
            @RequestParam(value = "excludeNoise", defaultValue = "true") boolean excludeNoise,
            HttpServletResponse response)
            throws IOException {
        // 先扫描并在写响应头之前完成全部校验：此后出错已无法再改写状态码与 JSON 错误体
        WorkspaceExportService.ExportPlan plan = exportService.plan(root, dir, excludeNoise);
        String fileName = plan.archiveRoot() + ".zip";

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/zip");
        response.setHeader(
                HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + asciiFallback(fileName) + "\"; filename*=UTF-8''" + urlEncode(fileName));
        // 体积在打包前即可算出（未压缩总量），提前告知便于浏览器显示进度
        response.setHeader("X-Export-Files", String.valueOf(plan.files().size()));
        response.setHeader("X-Export-Bytes", String.valueOf(plan.totalBytes()));

        try (OutputStream out = response.getOutputStream()) {
            WorkspaceExportService.ExportSummary summary = exportService.write(plan, out);
            log.info(
                    "导出 {} 完成：{} 个文件 / {} 字节，跳过 {} 个",
                    fileName,
                    summary.getFiles(),
                    summary.getBytes(),
                    summary.getSkipped().size());
        }
    }

    /** 下载文件名的 ASCII 兜底：非 ASCII 字符统一替换为下划线，避免老客户端解析头部失败。 */
    private static String asciiFallback(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            sb.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
        }
        return sb.toString();
    }

    /** 按 RFC 5987 编码下载文件名（中文/空格等走 filename*，保证浏览器拿到正确名字）。 */
    private static String urlEncode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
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
