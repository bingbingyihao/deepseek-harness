package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.RemoteServerSaveDTO;
import com.deepseek.harness.business.pojo.vo.RemoteServerVO;
import com.deepseek.harness.business.service.RemoteServerService;
import com.deepseek.harness.business.service.SshSessionManager;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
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
    private final SshSessionManager sshSessionManager;

    @GetMapping
    public ApiResult<List<RemoteServerVO>> list(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(remoteServerService.list(userId));
    }

    @PostMapping
    public ApiResult<RemoteServerVO> create(
            @RequestBody RemoteServerSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(remoteServerService.create(dto, userId));
    }

    @PatchMapping("/{id}")
    public ApiResult<RemoteServerVO> update(
            @PathVariable Long id,
            @RequestBody RemoteServerSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(remoteServerService.update(id, dto, userId));
    }

    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        remoteServerService.delete(id, userId);
        return ApiResult.ok();
    }

    /**
     * 连接测试 / 首次指纹探测：返回本次观测到的主机指纹。
     *
     * <p>这是 TOFU（首次使用即信任）流程的入口：未确认指纹的服务器无法连接执行命令
     * （见 {@code SshSessionManager#connect} 的 fail-closed 分支），
     * 用户必须先在这里拿到指纹、与服务器上的 {@code ssh-keygen -lf} 输出核对一致后，
     * 再调用 {@link #confirmHostKey} 落库，之后才允许执行命令。
     *
     * <p>已确认过指纹的服务器走严格模式：指纹不符会直接失败，不会返回一个「可以确认」的新指纹。
     */
    @PostMapping("/{id}/test")
    public ApiResult<Map<String, String>> testConnection(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 先校验归属：否则可以拿别人的 serverId 去探测主机指纹（等于知道对方有哪些机器）
        remoteServerService.require(id, userId);
        return ApiResult.ok(sshSessionManager.testConnection(id));
    }

    /**
     * 确认主机指纹（TOFU）：用户核对指纹后调用，落库后该服务器才允许连接。
     *
     * <p>这是防中间人的关键一步：连接建立阶段就会在密钥交换时比对这里保存的指纹，
     * 不匹配直接拒绝，密码不会发出去。
     */
    @PostMapping("/{id}/host-key")
    public ApiResult<RemoteServerVO> confirmHostKey(
            @PathVariable Long id,
            @RequestBody Map<String, String> body,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(remoteServerService.confirmHostKey(id, body.get("fingerprint"), userId));
    }
}
