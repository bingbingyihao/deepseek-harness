package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.RemoteServerSaveDTO;
import com.deepseek.harness.business.pojo.vo.RemoteServerVO;
import com.deepseek.harness.business.service.RemoteServerService;
import com.deepseek.harness.common.ApiResult;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 远程服务器管理 API（设置-服务器）。
 *
 * <p>所有接口都<b>不会返回密码原文</b>，只返回 {@code passwordConfigured}。
 * 密码在服务层即加密入库（见 {@code CryptoService}），既不出现在响应里，也不进模型上下文。
 */
@RestController
@RequestMapping("/api/v1/settings/servers")
@RequiredArgsConstructor
@Slf4j
public class RemoteServerController {

    private final RemoteServerService remoteServerService;

    @GetMapping
    public ApiResult<List<RemoteServerVO>> list() {
        return ApiResult.ok(remoteServerService.list());
    }

    @PostMapping
    public ApiResult<RemoteServerVO> create(@RequestBody RemoteServerSaveDTO dto) {
        return ApiResult.ok(remoteServerService.create(dto));
    }

    @PatchMapping("/{id}")
    public ApiResult<RemoteServerVO> update(@PathVariable Long id, @RequestBody RemoteServerSaveDTO dto) {
        return ApiResult.ok(remoteServerService.update(id, dto));
    }

    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        remoteServerService.delete(id);
        return ApiResult.ok();
    }

    /**
     * 确认主机指纹（TOFU）：用户核对指纹后调用，落库后该服务器才允许连接。
     *
     * <p>这是防中间人的关键一步：连接建立阶段就会在密钥交换时比对这里保存的指纹，
     * 不匹配直接拒绝，密码不会发出去。
     */
    @PostMapping("/{id}/host-key")
    public ApiResult<RemoteServerVO> confirmHostKey(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return ApiResult.ok(remoteServerService.confirmHostKey(id, body.get("fingerprint")));
    }
}
