package com.modules.mainapp.siteaccess;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class SiteAccessConfig implements WebMvcConfigurer {

    private final SiteAccessInterceptor siteAccessInterceptor;

    public SiteAccessConfig(SiteAccessInterceptor siteAccessInterceptor) {
        this.siteAccessInterceptor = siteAccessInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(siteAccessInterceptor).addPathPatterns("/api/public/**");
    }
}
