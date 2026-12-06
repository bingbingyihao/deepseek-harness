package com.deepseek.harness.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 业务层拦截器注册。
 *
 * <p>目前只有 {@link AuthGuardInterceptor} 一个。它挂在 {@code /api/**} 上而不是 {@code /**}：
 * 静态资源与前端路由不需要登录态，挂上去只会给每个页面请求多加一次判定。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final AuthGuardInterceptor authGuardInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authGuardInterceptor).addPathPatterns("/api/**");
    }
}
