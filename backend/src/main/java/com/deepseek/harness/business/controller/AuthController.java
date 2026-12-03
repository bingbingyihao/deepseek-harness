package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录相关接口（用户端与管理端共用）。
 *
 * <p>两端共用同一套登录与令牌：管理端只是<b>多要求一个 admin 角色</b>，
 * 不需要另建一套账号体系——否则同一个人要记两套口令，管理员还得在两处分别维护。
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController {

    private final UserService userService;
    private final TokenService tokenService;

    /** 登录请求体。 */
    public record LoginDTO(String username, String password) {}

    /** 改密请求体。 */
    public record ChangePasswordDTO(String oldPassword, String newPassword) {}

    /**
     * 健康检查（**免登录**）。
     *
     * <p>存在的意义：容器 healthcheck / Nginx 探活不能依赖登录态。
     * 这一条只回一个固定串，不查库、不暴露任何业务信息。
     */
    @GetMapping("/health")
    public ApiResult<Map<String, Object>> health() {
        return ApiResult.ok(Map.of("ok", true));
    }

    /**
     * 登录（**免登录**）。
     *
     * <p>返回令牌与用户信息。用户信息里不含任何口令相关字段。
     */
    @PostMapping("/login")
    public ApiResult<Map<String, Object>> login(@RequestBody LoginDTO dto) {
        SysUser user =
                userService.authenticate(dto == null ? null : dto.username(), dto == null ? null : dto.password());
        // 令牌里带上该用户当前的版本号：改密/重置口令后版本 +1，旧令牌会自动失效
        String token = tokenService.issue(user.getId(), user.getUsername(), user.tokenVersionOrZero());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        data.put("user", UserService.toVO(user));
        // 前端据此决定「登录后进用户端还是后台」；用户端也可以据此显示「进入后台」入口
        data.put("isAdmin", user.isAdmin());
        log.info("用户 {} 登录成功（角色 {}）", user.getUsername(), user.getRole());
        return ApiResult.ok(data);
    }

    /**
     * 当前登录用户信息。
     *
     * <p>前端在页面加载时用它确认「令牌还有效、我是谁」，避免拿着过期令牌去调业务接口再逐个报错。
     */
    @GetMapping("/me")
    public ApiResult<Map<String, Object>> me(@RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId) {
        SysUser user = userService.require(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user", UserService.toVO(user));
        data.put("isAdmin", user.isAdmin());
        return ApiResult.ok(data);
    }

    /** 修改自己的口令（需登录）。 */
    @PostMapping("/change-password")
    public ApiResult<Void> changePassword(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId, @RequestBody ChangePasswordDTO dto) {
        userService.changeOwnPassword(
                userId, dto == null ? null : dto.oldPassword(), dto == null ? null : dto.newPassword());
        return ApiResult.ok();
    }

    /**
     * 登出。
     *
     * <p><b>无状态令牌没有真正的「服务端失效」</b>：这里只是给前端一个明确的语义
     * （前端删掉本地令牌即可）。若将来需要强制下线某个会话，得引入令牌黑名单或改短有效期，
     * 那是另一件事，不做在这一版里。
     */
    @PostMapping("/logout")
    public ApiResult<Void> logout() {
        return ApiResult.ok();
    }
}
