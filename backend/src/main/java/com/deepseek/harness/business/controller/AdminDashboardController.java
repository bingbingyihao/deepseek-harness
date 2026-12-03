package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.dao.SysUserMapper;
import com.deepseek.harness.business.dao.TokenUsageMapper;
import com.deepseek.harness.business.service.TokenUsageService;
import com.deepseek.harness.common.ApiResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：概览与 token 消耗记录。
 *
 * <p>所有接口都在 {@code /api/v1/admin/**} 下，由 AuthFilter 统一要求 admin 角色。
 */
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminDashboardController {

    private final TokenUsageService tokenUsageService;
    private final SysUserMapper sysUserMapper;
    private final TokenUsageMapper tokenUsageMapper;

    /**
     * 首页概览。
     *
     * <p>计数用一条 SQL 一次取全（见 {@code SysUserMapper.overviewCounts}）：
     * 这些数字同屏展示，分多次查会出现「用户数已变、会话数还是旧的」的自相矛盾画面。
     */
    @GetMapping("/overview")
    public ApiResult<Map<String, Object>> overview() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("counts", sysUserMapper.overviewCounts());
        data.put("tokenSummary", tokenUsageService.summary());
        // 概览页只画最近 14 天与 Top5，更细的数据在专门的消耗页看
        data.put("trend", tokenUsageService.dailyTrend(14));
        data.put("topUsers", tokenUsageService.topUsers(5));
        return ApiResult.ok(data);
    }

    /** token 消耗汇总卡片。 */
    @GetMapping("/token-usage/summary")
    public ApiResult<Map<String, Object>> tokenSummary() {
        return ApiResult.ok(tokenUsageService.summary());
    }

    /** token 消耗明细（分页，可按会话/用户过滤）。 */
    @GetMapping("/token-usage")
    public ApiResult<Map<String, Object>> tokenUsage(
            @RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) Long userId,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "20") long size) {
        return ApiResult.ok(tokenUsageService.page(sessionId, userId, page, size));
    }

    /** 最近 N 天的消耗趋势。 */
    @GetMapping("/token-usage/trend")
    public ApiResult<List<Map<String, Object>>> trend(@RequestParam(defaultValue = "30") int days) {
        return ApiResult.ok(tokenUsageService.dailyTrend(days));
    }

    /** 按模型的消耗分布。 */
    @GetMapping("/token-usage/by-model")
    public ApiResult<List<Map<String, Object>>> byModel() {
        return ApiResult.ok(tokenUsageService.byModel());
    }

    /** 消耗最多的前 N 个用户。 */
    @GetMapping("/token-usage/top-users")
    public ApiResult<List<Map<String, Object>>> topUsers(@RequestParam(defaultValue = "10") int limit) {
        return ApiResult.ok(tokenUsageService.topUsers(limit));
    }
}
