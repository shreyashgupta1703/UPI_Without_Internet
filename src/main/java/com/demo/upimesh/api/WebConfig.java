package com.demo.upimesh.api;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final RateLimitInterceptor rateLimit;
    private final AdminAuthInterceptor adminAuth;

    public WebConfig(RateLimitInterceptor rateLimit, AdminAuthInterceptor adminAuth) {
        this.rateLimit = rateLimit;
        this.adminAuth = adminAuth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Order matters: throttle first (so credential guessing is rate limited), then authenticate.
        registry.addInterceptor(rateLimit).addPathPatterns("/api/**");
        registry.addInterceptor(adminAuth).addPathPatterns("/api/**");
    }
}
