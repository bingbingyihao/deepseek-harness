package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.common.ApiResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 上下文占用 REST API。 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/context")
@RequiredArgsConstructor
@Slf4j
public class ContextController {

    private final MessageService messageService;

    /** 获取会话上下文占用（单位 k tokens）。 */
    @GetMapping
    public ApiResult<ContextVO> get(@PathVariable Long sessionId) {
        return ApiResult.ok(messageService.getContext(sessionId));
    }
}
