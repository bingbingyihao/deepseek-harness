package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.ContextCompressService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.common.ApiResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 上下文占用 REST API。 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/context")
@RequiredArgsConstructor
@Slf4j
public class ContextController {

    private final MessageService messageService;

    private final ContextCompressService contextCompressService;

    private final ChatStreamService chatStreamService;

    /**
     * 手动压缩上下文：把会话已有的对话汇总成一条摘要，作为后续对话的上下文起点。
     *
     * <p>不限 80% 占用率：只要上下文里还有对话内容，用户可随时手动触发；返回压缩后的占用。
     */
    @PostMapping("/compress")
    public ApiResult<ContextVO> compress(@PathVariable Long sessionId) {
        return ApiResult.ok(contextCompressService.compress(sessionId));
    }

    /** 获取会话上下文占用（单位 k tokens）。 */
    @GetMapping
    public ApiResult<ContextVO> get(@PathVariable Long sessionId) {
        // 补上「正在生成、尚未落库」的实时增量：对话过程中前端轮询该接口即可看到占比持续增长
        return ApiResult.ok(messageService.getContext(sessionId, chatStreamService.liveContextChars(sessionId)));
    }
}
