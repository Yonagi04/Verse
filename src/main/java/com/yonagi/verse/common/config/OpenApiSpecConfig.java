package com.yonagi.verse.common.config;

import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.core.jackson.TypeNameResolver;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.filters.OpenApiMethodFilter;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verse 开放平台 OpenAPI 3.0 契约导出配置。
 *
 * <p>仅扫描标注 {@link OpenApiEndpoint} 且位于 {@code /openapi/v1/**} 的控制器，
 * 严禁暴露内部控制台 {@code /api/v1/**} 或运维端点，同时忽略 {@link CurrentUser} 认证上下文参数。</p>
 */
@Configuration
public class OpenApiSpecConfig {

    /**
     * 配置基础 OpenAPI 文档信息与 Bearer OpenAPI Key 安全方案，并注册 {@link CurrentUser} 参数忽略规则。
     *
     * @return OpenAPI 根文档定义
     */
    @Bean
    public OpenAPI verseOpenApi() {
        SpringDocUtils.getConfig().addAnnotationsToIgnore(CurrentUser.class);
        return new OpenAPI()
                .info(new Info()
                        .title("Verse OpenAPI")
                        .version("v1")
                        .description("Verse 统一 LLM 网关开放平台 RESTful 接口规范"))
                .components(new Components()
                        .addSecuritySchemes(OpenApiSpecCustomizer.SECURITY_SCHEME_NAME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("vok_<64-hex>")
                                .description("在个人中心「OpenAPI 密钥」页创建的 vok_ 前缀访问凭证")));
    }

    /**
     * 仅允许标注 {@link OpenApiEndpoint} 的控制器方法进入开放平台契约，防止内部接口意外暴露。
     *
     * @return 方法级过滤器
     */
    @Bean
    public OpenApiMethodFilter openApiEndpointMethodFilter() {
        return method -> method.getDeclaringClass().isAnnotationPresent(OpenApiEndpoint.class);
    }

    /**
     * 注册开放平台契约增强器（自动提取 {@code @OpenApiAccess} 扩展、中文分类、201 状态码与全局目录）。
     *
     * @param statusMapper  开放平台错误码 HTTP 状态映射器
     * @param readRpm       读请求单窗口上限
     * @param writeRpm      写请求单窗口上限
     * @param windowSeconds 限流固定时间窗口秒数
     * @return 契约自定义器
     */
    @Bean
    public OpenApiSpecCustomizer openApiSpecCustomizer(
            OpenApiHttpStatusMapper statusMapper,
            @Value("${verse.openapi.rate-limit.read-rpm:120}") int readRpm,
            @Value("${verse.openapi.rate-limit.write-rpm:60}") int writeRpm,
            @Value("${verse.openapi.rate-limit.window-seconds:60}") int windowSeconds) {
        return new OpenApiSpecCustomizer(statusMapper, readRpm, writeRpm, windowSeconds);
    }

    /**
     * 注册嵌套类无冲突命名解析器，避免不同 DTO 下同名内部类（如 {@code Full}/{@code Summary}/{@code Item}）
     * 在 {@code components.schemas} 中相互覆盖。
     *
     * @param objectMapperProvider Springdoc Jackson Mapper 提供器
     * @return 带嵌套类前缀命名的 ModelResolver
     */
    @Bean
    public ModelResolver openApiModelResolver(ObjectMapperProvider objectMapperProvider) {
        return new ModelResolver(objectMapperProvider.jsonMapper(), createNestedAwareTypeNameResolver());
    }

    static TypeNameResolver createNestedAwareTypeNameResolver() {
        return new TypeNameResolver() {
            @Override
            protected String getNameOfClass(Class<?> cls) {
                if (cls != null && cls.getEnclosingClass() != null
                        && cls.getName().startsWith("com.yonagi.verse.")) {
                    return cls.getEnclosingClass().getSimpleName() + "_" + cls.getSimpleName();
                }
                return super.getNameOfClass(cls);
            }
        };
    }

    /**
     * 注册 Java 21 {@code sealed interface} 多态 Schema 展开转换器。
     *
     * @return ModelConverter 实例
     */
    @Bean
    public OpenApiSealedModelConverter openApiSealedModelConverter() {
        return new OpenApiSealedModelConverter();
    }
}
