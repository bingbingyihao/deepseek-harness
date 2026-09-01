package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.UpdateConfigDTO;
import com.deepseek.harness.business.pojo.vo.ConfigVO;
import com.deepseek.harness.business.service.ConfigService;
import com.deepseek.harness.common.ApiResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 应用配置 REST API。 */
@RestController
@RequestMapping("/api/v1/config")
@RequiredArgsConstructor
@Slf4j
public class ConfigController {

    private final ConfigService configService;

    /** 获取配置项与可选值。 */
    @GetMapping
    public ApiResult<ConfigVO> get() {
        return ApiResult.ok(configService.get());
    }

    /** 更新配置（可只传需要修改的字段）。 */
    @PatchMapping
    public ApiResult<ConfigVO> update(@RequestBody UpdateConfigDTO dto) {
        return ApiResult.ok(configService.update(dto));
    }
}
