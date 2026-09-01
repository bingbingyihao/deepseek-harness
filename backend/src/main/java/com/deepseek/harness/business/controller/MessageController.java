package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.SendMessageDTO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.MessageVO;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.common.ApiResult;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 消息 REST API（含 SSE 流式对话）。 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/messages")
@RequiredArgsConstructor
@Slf4j
public class MessageController {

    private final MessageService messageService;
    private final ChatStreamService chatStreamService;

    /** 会话消息列表（按发送顺序）。 */
    @GetMapping
    public ApiResult<ItemsVO<MessageVO>> list(@PathVariable Long sessionId) {
        return ApiResult.ok(new ItemsVO<>(messageService.listBySession(sessionId)));
    }

    /** 发送消息：返回 SSE 事件流（text/event-stream）。 */
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(@PathVariable Long sessionId, @Valid @RequestBody SendMessageDTO dto) {
        log.info("收到会话 {} 的流式对话请求: {}", sessionId, dto.getContent());
        return chatStreamService.stream(sessionId, dto.getContent());
    }
}
