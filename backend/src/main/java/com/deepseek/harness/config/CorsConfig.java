package com.deepseek.harness.config;

import com.deepseek.harness.business.config.HarnessProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域配置：仅放行本地开发/桌面前端的固定来源（精确匹配，禁止通配 + 不启用凭证）。
 *
 * <p>正常部署下前端与后端同源反代，CORS 实际不会被触发；此处白名单只服务
 * 「前端直连后端」的调试场景，避免任意网站读取本机高权限 API 的响应。
 */
@Configuration
@RequiredArgsConstructor
public class CorsConfig implements WebMvcConfigurer {

    private final HarnessProperties props;

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(props.getCorsAllowedOrigins().toArray(new String[0]))
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(false)
                .maxAge(3600);
    }
}
