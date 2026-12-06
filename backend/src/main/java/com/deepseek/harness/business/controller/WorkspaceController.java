package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.CreateWorkspaceDTO;
import com.deepseek.harness.business.pojo.dto.UpdateWorkspaceDTO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.WorkspaceVO;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 工作区 REST API。 */
@RestController
@RequestMapping("/api/v1/workspaces")
@RequiredArgsConstructor
@Slf4j
public class WorkspaceController {

    private final WorkspaceService workspaceService;

    /** 获取工作区列表。 */
    @GetMapping
    public ApiResult<ItemsVO<WorkspaceVO>> list(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(new ItemsVO<>(workspaceService.list(userId)));
    }

    /** 目录浏览（文件夹选择器逐层导航用）。 */
    @GetMapping("/browse")
    public ApiResult<Map<String, Object>> browse(@RequestParam(required = false) String path) {
        return ApiResult.ok(workspaceService.browse(path));
    }

    /** 新建工作区。 */
    @PostMapping
    public ApiResult<WorkspaceVO> create(
            @Valid @RequestBody CreateWorkspaceDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(workspaceService.create(dto.getName(), dto.getPath(), userId));
    }

    /** 工作区详情。 */
    @GetMapping("/{id}")
    public ApiResult<WorkspaceVO> get(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(workspaceService.get(id, userId));
    }

    /** 更新工作区（名称 / 根目录路径）。 */
    @PatchMapping("/{id}")
    public ApiResult<WorkspaceVO> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateWorkspaceDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(workspaceService.update(id, dto, userId));
    }
}
