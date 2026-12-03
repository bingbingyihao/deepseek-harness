package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.service.TokenUsageService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户端：我自己的 token 消耗（个人中心）。
 *
 * <p><b>刻意不提供 userId 入参</b>：身份只来自登录令牌。
 * 一旦允许前端传 userId，就等于把「看谁的用量」交给客户端决定——
 * 这属于最容易发生的越权（改个数字就能看同事用了多少 token）。
 *
 * <p>与后台 {@code /api/v1/admin/token-usage/**} 的区别只是数据范围：
 * 那边是全站盘子且要求 admin 角色，这边恒定是「当前登录人自己」。
 */
@RestController
@RequestMapping("/api/v1/me/token-usage")
@RequiredArgsConstructor
public class MyTokenUsageController {

    private final TokenUsageService tokenUsageService;

    /**
     * 个人消耗概览：一次返回汇总 + 趋势 + 按模型 + 按会话。
     *
     * <p>为什么合成一个接口而不是四个：个人中心是单屏展示，四段数据共用同一个页面生命周期。
     * 拆成四个请求会带来「四份加载中/四份错误」的状态管理，且首屏要等最慢的那个。
     * 这里的聚合量都很小（都带 user_id 条件），一次查完最省事。
     */
    @GetMapping
    public ApiResult<Map<String, Object>> overview(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            @RequestParam(defaultValue = "14") int days) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (userId == null) {
            // 登录校验被关闭时没有身份，返回空盘子而不是报错：
            // 个人中心此时本就无从统计，报错只会让页面整块变红。
            out.put("summary", Map.of());
            out.put("trend", java.util.List.of());
            out.put("byModel", java.util.List.of());
            out.put("bySession", java.util.List.of());
            return ApiResult.ok(out);
        }
        out.put("summary", tokenUsageService.summaryOfUser(userId));
        out.put("trend", tokenUsageService.dailyTrendOfUser(userId, days));
        out.put("byModel", tokenUsageService.byModelOfUser(userId));
        out.put("bySession", tokenUsageService.bySessionOfUser(userId, 10));
        return ApiResult.ok(out);
    }
}
