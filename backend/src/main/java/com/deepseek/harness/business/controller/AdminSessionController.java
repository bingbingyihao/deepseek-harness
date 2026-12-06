package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.dao.TokenUsageMapper;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：会话管理。
 *
 * <p><b>只做「查看 + 清理」，不做「代用户继续对话」</b>：
 * 管理员需要的是「谁在用、用了多少、占了多少空间、有没有失控的会话」，
 * 而不是进入别人的对话里改内容。后者既没有正当用途，又会让「管理员能看全部对话」
 * 这件事从审计手段变成篡改风险。
 *
 * <p>因此这里的能力边界是：列表 / 详情 / 删除 / 恢复。
 * 删除走既有的软删除语义（{@link SessionService#delete}），可恢复——管理员误删的代价
 * 和用户误删一样需要退路。
 *
 * <p><b>按归属人隔离</b>：管理员在这里看到的也只是「自己的会话」，与用户端一致——
 * 管理员身份只决定「能进后台」和「能管理用户账号」，不决定「能看别人的对话」。
 * 这条边界让「管理员」不再等于「可读全站聊天记录」，越权面显著变小。
 */
@RestController
@RequestMapping("/api/v1/admin/sessions")
@RequiredArgsConstructor
public class AdminSessionController {

    private final SessionService sessionService;
    private final TokenUsageMapper tokenUsageMapper;

    /**
     * 会话列表（<b>只看当前管理员自己的</b>；可选带上已删除的）。
     *
     * <p>直接复用 {@code SessionService.list(ownerId, ...)} / {@code listDeleted(ownerId)}，不另写查询：
     * 会话列表的字段拼装（工作区名、消息数等）本来就有一处实现，
     * 后台再写一遍必然随着字段演进而逐渐不一致。
     */
    @GetMapping
    public ApiResult<Map<String, Object>> list(
            @RequestParam(defaultValue = "false") boolean includeDeleted,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<?> items = sessionService.list(userId, null);
        List<?> deleted = includeDeleted ? sessionService.listDeleted(userId) : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("deleted", deleted);
        out.put("activeCount", items.size());
        out.put("deletedCount", deleted.size());
        // 升级前的历史会话没有归属人，对所有人不可见。这里明确告诉界面还有多少条，
        // 否则管理员会以为「数据丢了」——实际是它们等着被认领（见 schema.sql 的迁移语句）。
        out.put("orphanCount", sessionService.countOrphans());
        return ApiResult.ok(out);
    }

    /**
     * 会话详情（含该会话的 token 消耗汇总；只能看自己的）。
     *
     * <p>用 {@code getIncludingDeleted(ownerId, id)} 而不是 {@code get}：后台要能查看
     * 「最近删除」里那条会话的详情。否则回收站的「详情」按钮点了永远报
     * 「会话不存在」，按钮等于坏的。
     *
     * <p>响应里带 {@code deleted} 标记（取自 SessionVO），让界面能明确说明
     * 「这条已在回收站」，而不是让人误以为看的是活跃会话。
     */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        SessionVO session = sessionService.getIncludingDeleted(userId, id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session", session);
        // 单个会话的消耗：按 session_id 聚合，让管理员能回答「这个会话为什么这么贵」
        out.put(
                "tokenUsage",
                tokenUsageMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                                com.deepseek.harness.business.pojo.entity.TokenUsage>()
                        .eq(com.deepseek.harness.business.pojo.entity.TokenUsage::getSessionId, id)
                        .orderByDesc(com.deepseek.harness.business.pojo.entity.TokenUsage::getId)
                        .last("LIMIT 100")));
        return ApiResult.ok(out);
    }

    /** 删除会话（软删除，可在「最近删除」里恢复；只能删自己的）。 */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.require(userId, id);
        sessionService.delete(id);
        return ApiResult.ok();
    }

    /**
     * 恢复被软删除的会话（只能恢复自己的）。
     *
     * <p>用 <b>POST</b> 而不是 GET：这是一个改变状态的写操作。写成 GET 的实际风险
     * 不只是「语义不规范」——GET 会被浏览器预取、被爬虫/安全扫描器批量请求、
     * 被 {@code <img>}/{@code <link>} 这类零成本标签触发，一次误扫就能把回收站条目全部恢复；
     * 另外将来若有任何防线按 method 分流，GET 写操作会默默绕开它。
     */
    @PostMapping("/{id}/restore")
    public ApiResult<Object> restore(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 恢复对象是已软删除的会话，require 视其为不存在，故归属校验走 getIncludingDeleted
        sessionService.getIncludingDeleted(userId, id);
        return ApiResult.ok(sessionService.restore(id));
    }

    /** 彻底删除（不可恢复；只能删自己的）。 */
    @DeleteMapping("/{id}/purge")
    public ApiResult<Void> purge(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        sessionService.getIncludingDeleted(userId, id);
        sessionService.purge(id);
        return ApiResult.ok();
    }
}
