package com.fanr.imserver.config;

import com.fanr.imserver.auth.TokenAuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层配置：把登录拦截器挂到需要鉴权的路径上。
 *
 * 规则：
 *   /api/**            全部需要登录
 *   /api/login         例外，登录本身当然不能要求已登录
 *   /api/ping          例外，留作健康检查/排查用
 *   /api/messages      需要登录（后面第 7 步实现）
 *
 * 注意 excludePathPatterns 用的是 Ant 风格通配，写 "/api/login" 精确匹配，
 * 写成 "/api/login/**" 会漏掉 /api/login 本身。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final TokenAuthInterceptor tokenAuthInterceptor;

    public WebConfig(TokenAuthInterceptor tokenAuthInterceptor) {
        this.tokenAuthInterceptor = tokenAuthInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(tokenAuthInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/login", "/api/ping");
    }
}