package com.deepseek.harness.config;

import com.deepseek.harness.business.rate.RateLimitInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 业务层拦截器注册。
 *
 * <p><b>顺序很重要</b>，不要随意调换：
 *
 * <ol>
 *   <li>{@link AuthGuardInterceptor}：先确认「到了业务层确实有身份」，
 *       没有就 401 并短路；</li>
 *   <li>{@link RateLimitInterceptor}：再按用户维度限流。
 *       它依赖 {@code authUserId}，因此必须排在鉴权之后。</li>
 * </ol>
 *
 * <p>若把限流放在前面，未登录请求会先被计数——把桶消耗在「本来就要 401」的请求上，
 * 反而让真正的登录用户被限流。
 *
 * <p>两者都挂在 {@code /api/**} 上而不是 {@code /**}：静态资源与前端路由不需要这些判定。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final AuthGuardInterceptor authGuardInterceptor;
    private final RateLimitInterceptor rateLimitInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authGuardInterceptor).addPathPatterns("/api/**").order(0);
        registry.addInterceptor(rateLimitInterceptor).addPathPatterns("/api/**").order(1);
    }
}
