package com.yonagi.verse.common.config;

import com.alibaba.fastjson2.JSON;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.ApiKeyAuthenticationFilter;
import com.yonagi.verse.common.security.CostReconciliationSessionRoutes;
import com.yonagi.verse.common.security.JwtAuthenticationFilter;
import com.yonagi.verse.common.security.OpenApiAuthenticationFilter;
import com.yonagi.verse.common.security.OpenApiPaths;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.http.HttpMethod;

import java.util.Arrays;
import java.util.List;

/**
 * Spring Security 配置 — JWT 认证 + 方法级鉴权
 *
 * @author Yonagi
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final OpenApiAuthenticationFilter openApiAuthenticationFilter;
    private final ApiKeyAuthenticationFilter apiKeyAuthenticationFilter;

    /**
     * JWT 认证白名单路径，从 yml 配置读取（如 LLM 调用接口使用 API Key 独立认证）
     */
    @Value("${verse.security.ignore-paths}")
    private String ignorePathsStr;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        List<String> ignorePaths = Arrays.asList(ignorePathsStr.split(","));
        RequestMatcher[] ignoreMatchers = ignorePaths.stream()
                .map(AntPathRequestMatcher::new)
                .toArray(RequestMatcher[]::new);

        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, CostReconciliationSessionRoutes.EXCHANGE_PATH).permitAll()
                        .requestMatchers(CostReconciliationSessionRoutes.BASE_PATH + "/**",
                                CostReconciliationSessionRoutes.BATCHES_PREFIX + "**").authenticated()
                        // 开放平台及控制台密钥管理接口均禁止通过可配置白名单绕过认证。
                        .requestMatchers("/openapi", "/openapi/**", "/api/v1/openapi-keys", "/api/v1/openapi-keys/**").authenticated()
                        // 开放平台 OpenAPI 3.0 静态元数据契约仅开放只读 GET，不含任何业务或租户数据。
                        .requestMatchers(HttpMethod.GET, OpenApiPaths.SPEC_PATH).permitAll()
                        // 广场读取及短效下载能力均不能绕过账号登录，优先于可配置白名单。
                        .requestMatchers("/api/v1/skills", "/api/v1/skills/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/external/flows/*/attach-current-user").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/external/providers", "/api/v1/auth/external/callback/google",
                                "/api/v1/auth/external/callback/github", "/api/v1/auth/external/callback/gitlab",
                                "/api/v1/auth/external/callback/feishu", "/api/v1/auth/external/flows/*",
                                "/api/v1/users/hasUsername").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/external/flows", "/api/v1/auth/external/flows/*/complete",
                                "/api/v1/auth/external/flows/*/register", "/api/v1/auth/external/flows/*/continue-binding",
                                "/api/v1/auth/external/flows/*/cancel", "/api/v1/auth/external/flows/*/acknowledge").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/billing/webhooks/*").permitAll()
                        .requestMatchers("/api/v1/openai/**", "/api/v1/rerank").permitAll()
                        .requestMatchers(ignoreMatchers).permitAll()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(openApiAuthenticationFilter, JwtAuthenticationFilter.class)
                .addFilterBefore(apiKeyAuthenticationFilter, OpenApiAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json;charset=UTF-8");
                            Result<Void> result;
                            if (OpenApiPaths.isOpenApiPath(request)) {
                                String requestId = OpenApiRequestIds.current(request);
                                response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
                                result = Results.failure(
                                        OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING.code(),
                                        OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING.message())
                                        .setRequestId(requestId);
                            } else {
                                result = Results.failure(
                                        BaseErrorCode.TOKEN_MISSING.code(),
                                        BaseErrorCode.TOKEN_MISSING.message());
                            }
                            response.getWriter().write(JSON.toJSONString(result));
                        })
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json;charset=UTF-8");
                            Result<Void> result;
                            if (OpenApiPaths.isOpenApiPath(request)) {
                                String requestId = OpenApiRequestIds.current(request);
                                response.setHeader(OpenApiRequestIds.HEADER_NAME, requestId);
                                result = Results.failure(BaseErrorCode.CLIENT_ERROR.code(), "权限不足")
                                        .setRequestId(requestId);
                            } else {
                                result = Results.failure(
                                        BaseErrorCode.TOKEN_INVALID.code(), "权限不足");
                            }
                            response.getWriter().write(JSON.toJSONString(result));
                        })
                );

        return http.build();
    }
}
