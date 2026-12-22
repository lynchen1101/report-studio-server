package com.reportstudio.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class SaTokenConfigure implements WebMvcConfigurer {
    private static final Logger LOG = LoggerFactory.getLogger(SaTokenConfigure.class);
    private final boolean authRequired;

    public SaTokenConfigure(@Value("${report-studio.auth-required:false}") boolean authRequired) {
        this.authRequired = authRequired;
    }

    @PostConstruct
    void logMode() {
        if (!authRequired) {
            LOG.warn("接口登录校验已关闭。设置 REPORT_STUDIO_AUTH_REQUIRED=true 后恢复");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!authRequired) {
            return;
        }
        registry.addInterceptor(new SaInterceptor(handle -> StpUtil.checkLogin()))
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/login", "/api/health");
    }
}
