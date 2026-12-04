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

    /**
     * 下载用短时效令牌的有效期（秒）。
     *
     * <p>只需覆盖「浏览器把请求发出去」这一段：鉴权在请求开始时做一次，
     * 之后大文件是持续传输，不再重复校验。60 秒足够，也短到没有留存价值。
     */
    private static final long DOWNLOAD_TOKEN_SECONDS = 60;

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
     *
     * <p><b>用户端与管理端的「登录闸门」和「登录态心跳」都依赖本接口</b>：
     * <ul>
     *   <li>闸门（App.vue#ensureLoggedIn）：本地有令牌也要回后端验一次，
     *       不验就会先渲染出完整界面、再被一串 401 顶回来；</li>
     *   <li>心跳（App.vue#checkSession）：定时问一次，管理员改了口令或停用账号时能把人踢回登录页。</li>
     * </ul>
     *
     * <p><b>本接口一旦缺失或改名，表现就是「每次刷新页面都跳登录页」</b>——
     * 闸门拿不到用户信息，只能按「登录态失效」处理。回归用例见 AuthMeEndpointTest。
     */
    @GetMapping("/me")
    public ApiResult<Map<String, Object>> me(@RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId) {
        SysUser user = userService.require(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user", UserService.toVO(user));
        data.put("isAdmin", user.isAdmin());
        return ApiResult.ok(data);
    }
    /**
     * 为「浏览器直发请求」签发一个短时效令牌（需登录）。
     *
     * <p>使用场景：导出 ZIP、下载产物、图片预览这类请求由浏览器直接发起
     * （顶层导航或 {@code <img src>}），<b>无法附加 X-Auth-Token 请求头</b>，
     * 只认请求头就会一律 401。前端先调本接口拿一个几十秒有效的令牌，
     * 再拼进下载 URL 的查询参数。
     *
     * <p>为什么不直接把长效令牌放进 URL：
     * URL 会进访问日志、浏览器历史、Referer 头，长效令牌出现在那里等于长期凭证泄露。
     * 短时效令牌即使被记录，几十秒后自动失效；它仍绑定令牌版本校验，
     * 用户改密后立刻不可用。
     *
     * <p>有效期 60 秒：足够浏览器把下载请求发出去（大文件是发出后持续传输，
     * 校验只在请求开始时做一次），又短到没有留存价值。
     */
    @PostMapping("/download-token")
    public ApiResult<Map<String, Object>> downloadToken(@RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long userId) {
        SysUser user = userService.require(userId);
        String token = tokenService.issueShortLived(
                user.getId(), user.getUsername(), user.tokenVersionOrZero(), DOWNLOAD_TOKEN_SECONDS);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        data.put("expiresIn", DOWNLOAD_TOKEN_SECONDS);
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
