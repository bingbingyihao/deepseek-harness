package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.SaveFileContentDTO;
import com.deepseek.harness.business.service.FileService;
import com.deepseek.harness.common.ApiResult;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 文件编辑 REST API（编辑器页面的目录树浏览 / 读取 / 保存）。
 *
 * <p>所有接口都要求携带 root（工作区根目录绝对路径），且目标路径必须在 root 之内，
 * 与 AI 工具的工作区约束保持一致。
 */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
@Slf4j
public class FileController {

    private final FileService fileService;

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

    /** 保存文本文件（UTF-8 覆盖写入）。 */
    @PutMapping("/content")
    public ApiResult<Map<String, Object>> save(@Valid @RequestBody SaveFileContentDTO dto) {
        return ApiResult.ok(fileService.save(dto.getRoot(), dto.getPath(), dto.getContent()));
    }
}
