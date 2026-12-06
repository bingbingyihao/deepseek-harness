package com.deepseek.harness.business.controller;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.service.TokenService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.GlobalExceptionHandler;
import com.deepseek.harness.config.AuthFilter;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * {@code GET /api/v1/auth/me} 的回归测试。
 *
 * <p><b>这个接口曾经被误删</b>（修导出 401 时，一次大段替换把 {@code me()} 方法连同
 * 它的 {@code @GetMapping} 一起覆盖掉了），表现为：<b>每次刷新页面都跳登录页</b>。
 * 原因是前端 App.vue 的登录闸门 {@code ensureLoggedIn()} 必须先调本接口确认令牌有效，
 * 接口不存在 → 404 → 闸门按「登录态失效」处理 → 清本地令牌 → 回登录页。
 *
 * <p>而这类删除<b>编译期完全发现不了</b>：Controller 少一个方法仍然能编译、能启动、
 * 单测也全绿，只有真的用浏览器刷新才暴露。所以这里用「反射确认映射存在」+
 * 「HTTP 层确认返回结构」两道断言把它钉住。
 */
class AuthMeEndpointTest {

    /** 断言映射存在：一旦方法被删或改了路径，这条立刻红。 */
    @Test
    void meEndpointIsMappedAtExpectedPath() throws Exception {
        Method me = AuthController.class.getDeclaredMethod("me", Long.class);
        GetMapping mapping = me.getAnnotation(GetMapping.class);
        assertNotNull(mapping, "AuthController#me 必须带 @GetMapping，否则前端登录闸门会 404");
        // 类级映射是 /api/v1/auth，方法级必须是 /me：前后端约定的完整路径是 /api/v1/auth/me
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new String[] {"/me"}, mapping.value(), "方法级路径必须是 /me（完整路径 /api/v1/auth/me）");
    }

    /** 断言返回结构：前端读的是 data.user 与 data.isAdmin，缺一个就会拿不到身份。 */
    @Test
    void meReturnsUserAndAdminFlag() throws Exception {
        // 直接构造控制器并调用：不依赖数据库，只验证「用 userId 查出来之后拼成什么」
        UserService stub = new UserService(null) {
            @Override
            public SysUser require(Long id) {
                SysUser u = new SysUser();
                u.setId(id);
                u.setUsername("alice");
                u.setDisplayName("Alice");
                u.setRole(SysUser.ROLE_ADMIN);
                u.setStatus(1);
                u.setTokenVersion(0);
                return u;
            }
        };
        AuthController controller = new AuthController(stub, (TokenService) null, null, null);

        var result = controller.me(7L);
        var data = result.getData();
        assertNotNull(data, "data 不能为空");
        assertNotNull(data.get("user"), "前端需要 data.user 来确定「我是谁」");
        assertNotNull(data.get("isAdmin"), "前端需要 data.isAdmin 来决定是否显示后台入口");
        org.junit.jupiter.api.Assertions.assertEquals(true, data.get("isAdmin"));

        @SuppressWarnings("unchecked")
        var user = (java.util.Map<String, Object>) data.get("user");
        org.junit.jupiter.api.Assertions.assertEquals("alice", user.get("username"));
        // 绝不能把口令哈希下发出去
        org.junit.jupiter.api.Assertions.assertFalse(user.containsKey("passwordHash"), "VO 不得包含口令哈希");
    }

    /** 端到端确认路径真的能被路由到（走 filter 白名单之外：登录态由 ATTR_USER_ID 提供）。 */
    @Test
    void meIsReachableOverHttp() throws Exception {
        UserService stub = new UserService(null) {
            @Override
            public SysUser require(Long id) {
                SysUser u = new SysUser();
                u.setId(id);
                u.setUsername("bob");
                u.setRole(SysUser.ROLE_USER);
                u.setStatus(1);
                u.setTokenVersion(0);
                return u;
            }
        };
        var mockMvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new AuthController(stub, (TokenService) null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get("/api/v1/auth/me").requestAttr(AuthFilter.ATTR_USER_ID, 9L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.user.username").value("bob"))
                .andExpect(jsonPath("$.data.isAdmin").value(false));
    }
}
