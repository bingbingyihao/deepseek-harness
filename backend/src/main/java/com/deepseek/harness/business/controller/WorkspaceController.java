package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.WorkspaceVO;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.common.ApiResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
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
    public ApiResult<ItemsVO<WorkspaceVO>> list() {
        return ApiResult.ok(new ItemsVO<>(workspaceService.list()));
    }
}
