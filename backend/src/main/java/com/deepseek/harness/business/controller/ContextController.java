package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.vo.ContextVO;
import com.deepseek.harness.business.service.ChatStreamService;
import com.deepseek.harness.business.service.ContextCompressService;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 上下文占用 REST API。
 *
 * <p><b>本控制器的每个入口都以 {@code sessionService.require(userId, sessionId)} 开头</b>：
 * 上下文是会话的内容，会话隔离了却不隔离上下文等于什么都没做。
 *
 * <p>这两个接口此前<b>完全没有取 userId</b>。{@code AuthGuardInterceptor} 只校验
 * 「到了业务层有没有身份」，不校验「这条数据是不是你的」，于是任何登录用户枚举
 * sessionId 就能读别人的上下文占用；{@code /compress} 更是<b>写操作</b>——
 * 会往别人会话里插入一条摘要消息，篡改其上下文起点。
 *
 * <p>归属校验必须走双参 {@code require(userId, id)}：单参 {@code require(id)}
 * 按设计<b>不做归属校验</b>（内部链路用），而
 * {@code ContextCompressService#compress} 内部调的就是单参版本，所以这一层不能省。
 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/context")
@RequiredArgsConstructor
@Slf4j
public class ContextController {

    private final MessageService messageService;

    private final ContextCompressService contextCompressService;

    private final ChatStreamService chatStreamService;

    /** 会话归属校验：不属于自己时抛 404（403 等于承认「这条存在」，可被用来枚举 id）。 */
    private final SessionService sessionService;

    /**
     * 手动压缩上下文：把会话已有的对话汇总成一条摘要，作为后续对话的上下文起点。
     *
     * <p>不限 80% 占用率：只要上下文里还有对话内容，用户可随时手动触发；返回压缩后的占用。
     *
     * <p><b>这是写操作</b>（会落一条 {@code role=summary} 消息），归属校验必须在调用前完成。
     */
    @PostMapping("/compress")
    public ApiResult<ContextVO> compress(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, sessionId);
        return ApiResult.ok(contextCompressService.compress(sessionId));
    }

    /** 获取会话上下文占用（单位 k tokens）。 */
    @GetMapping
    public ApiResult<ContextVO> get(
            @PathVariable Long sessionId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, sessionId);
        // 补上「正在生成、尚未落库」的实时增量：对话过程中前端轮询该接口即可看到占比持续增长
        return ApiResult.ok(messageService.getContext(sessionId, chatStreamService.liveContextChars(sessionId)));
    }
}
