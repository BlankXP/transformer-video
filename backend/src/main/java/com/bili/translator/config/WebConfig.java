package com.bili.translator.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final String FRONTEND = "app-frontend/";
    private final AppProperties appProperties;
    private final AsyncTaskExecutor mediaResponses;
    private final JwtAuthInterceptor jwtAuth;

    public WebConfig(AppProperties appProperties, @Qualifier("mediaResponseExecutor") AsyncTaskExecutor mediaResponses,
                     JwtAuthInterceptor jwtAuth) {
        this.appProperties = appProperties;
        this.mediaResponses = mediaResponses;
        this.jwtAuth = jwtAuth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(jwtAuth);
    }

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(mediaResponses).setDefaultTimeout(360_000);
    }

    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilterRegistration() {
        CorsConfiguration config = new CorsConfiguration();
        // 同源部署（默认）不放开任何跨域来源；只有显式配置 ALLOWED_ORIGINS 才放行。
        // 令牌走 Authorization 头、不带 Cookie，但仍没必要为同源页面开跨域口子。
        List<String> origins = parseOrigins(appProperties.getAllowedOrigins());
        if (!origins.isEmpty()) {
            config.setAllowedOriginPatterns(origins);
        }
        config.addAllowedMethod("*");
        config.addAllowedHeader("*");
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        // 先应用受信任的转发头，再比较外部 URL 与 Origin。
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return bean;
    }

    /** 逗号分隔的来源列表，空串与空白项都会被丢掉 */
    static List<String> parseOrigins(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    /**
     * 由一体化构建提供前端资源，开发期也可通过 Vite 代理访问后端。
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // vite 产物文件名带 contenthash，可以放心长缓存
        registry.addResourceHandler("/assets/**")
                .addResourceLocations("classpath:/" + FRONTEND + "assets/")
                .setCacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic());

        // 其余路径：命中文件就返回，否则回退 index.html，把路由交给前端
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/" + FRONTEND)
                .setCacheControl(CacheControl.noCache())
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws IOException {
                        // /api、/ws 不参与 SPA 回退，否则拼错的接口路径会返回一段 HTML 而不是 404 JSON
                        if (resourcePath.equals("api") || resourcePath.equals("ws")
                                || resourcePath.startsWith("api/") || resourcePath.startsWith("ws/")) {
                            return null;
                        }
                        Resource requested = super.getResource(resourcePath, location);
                        if (requested != null && !resourcePath.isEmpty()) {
                            return requested;
                        }
                        Resource index = new ClassPathResource(FRONTEND + "index.html");
                        return index.exists() ? index : null;
                    }
                });
    }
}
