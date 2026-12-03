package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：用户管理。
 *
 * <p>路径在 {@code /api/v1/admin/**} 下，由 {@link AuthFilter} 统一要求 admin 角色，
 * 因此这里<b>不再逐个方法加权限注解</b>——过滤器的前缀检查保证「新增的后台接口默认受保护」。
 */
@RestController
@RequestMapping("/api/v1/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final UserService userService;

    /** 新建用户请求体。 */
    public record CreateUserDTO(String username, String password, String displayName, String role, String remark) {}

    /** 更新用户请求体（不含口令，口令走独立接口）。 */
    public record UpdateUserDTO(String displayName, String role, Integer status, String remark) {}

    /** 重置口令请求体。 */
    public record ResetPasswordDTO(String password) {}

    /** 用户分页列表。 */
    @GetMapping
    public ApiResult<Map<String, Object>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") long page,
            @RequestParam(defaultValue = "20") long size) {
        return ApiResult.ok(userService.page(keyword, page, size));
    }

    /** 用户详情。 */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> get(@PathVariable Long id) {
        return ApiResult.ok(UserService.toVO(userService.require(id)));
    }

    /** 新建用户。 */
    @PostMapping
    public ApiResult<Map<String, Object>> create(@RequestBody CreateUserDTO dto) {
        return ApiResult.ok(
                userService.create(dto.username(), dto.password(), dto.displayName(), dto.role(), dto.remark()));
    }

    /** 修改用户（显示名 / 角色 / 状态 / 备注）。 */
    @PutMapping("/{id}")
    public ApiResult<Map<String, Object>> update(@PathVariable Long id, @RequestBody UpdateUserDTO dto) {
        return ApiResult.ok(userService.update(id, dto.displayName(), dto.role(), dto.status(), dto.remark()));
    }

    /** 重置某个用户的口令（管理员操作，无需旧口令）。 */
    @PostMapping("/{id}/reset-password")
    public ApiResult<Void> resetPassword(@PathVariable Long id, @RequestBody ResetPasswordDTO dto) {
        userService.resetPassword(id, dto == null ? null : dto.password());
        return ApiResult.ok();
    }

    /** 删除用户（不能删自己、不能删最后一个管理员）。 */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID) Long operatorId) {
        userService.delete(id, operatorId);
        return ApiResult.ok();
    }
}
