package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.UpdateConfigDTO;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.business.service.ConfigService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 应用配置 REST API（<b>按登录用户隔离</b>）。
 *
 * <p>userId 一律从登录态取（{@link AuthFilter} 校验通过后放进请求属性），
 * 而不是由前端传参——否则任何人改一下请求就能读写别人的配置。
 * 这与既有 SessionController 的做法一致（{@code sessionService.require(userId, id)}）。
 */
@RestController
@RequestMapping("/api/v1/config")
@RequiredArgsConstructor
@Slf4j
public class ConfigController {

    private final ConfigService configService;

    /** 获取当前用户的配置项与可选值。 */
    @GetMapping
    public ApiResult<ConfigVO> get(@RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(configService.get(userId));
    }

    /** 更新当前用户的配置（可只传需要修改的字段）。 */
    @PatchMapping
    public ApiResult<ConfigVO> update(
            @RequestBody UpdateConfigDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(configService.update(dto, userId));
    }
}
