package com.yonagi.verse.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全仓 OpenAPI 控制器授权声明目录守卫。
 *
 * <p>扫描 {@code com.yonagi.verse} 下全部生产 {@link RestController}，硬阻断以下三类安全盲区：</p>
 * <ol>
 *   <li>任意映射在 {@code /openapi} 或 {@code /openapi/**} 下的控制器遗漏 {@link OpenApiEndpoint}；</li>
 *   <li>任意 {@link OpenApiEndpoint} 控制器映射了非 OpenAPI 路径，或其方法遗漏 {@link OpenApiAccess}；</li>
 *   <li>路径包含 {@code {tenantId}} 的 OpenAPI 端点错标为非 {@link OpenApiTenantScopeMode#PATH_TENANT}（或反之）。</li>
 * </ol>
 */
class OpenApiAccessCatalogueTest {

    @Test
    void everyOpenApiRouteHasEndpointAndValidAccessDeclaration() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        int verifiedOpenApiMethods = 0;
        List<String> violations = new ArrayList<>();

        for (var bean : scanner.findCandidateComponents("com.yonagi.verse")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (!isProductionController(type)) {
                continue;
            }
            boolean hasEndpointMarker = type.isAnnotationPresent(OpenApiEndpoint.class);
            RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] classPaths = (classMapping != null && classMapping.path().length > 0)
                    ? classMapping.path()
                    : new String[]{""};

            for (Method method : type.getDeclaredMethods()) {
                RequestMapping methodMapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (methodMapping == null) {
                    continue;
                }
                String[] methodPaths = methodMapping.path().length > 0 ? methodMapping.path() : new String[]{""};
                for (String base : classPaths) {
                    for (String sub : methodPaths) {
                        String fullPath = normalizePath(base, sub);
                        boolean isOpenApi = OpenApiPaths.isOpenApiPath(fullPath);

                        if (isOpenApi && !hasEndpointMarker) {
                            violations.add(type.getSimpleName() + "#" + method.getName()
                                    + " 映射 OpenAPI 路径 " + fullPath + " 但类上缺少 @OpenApiEndpoint");
                            continue;
                        }
                        if (!isOpenApi && hasEndpointMarker) {
                            violations.add(type.getSimpleName() + "#" + method.getName()
                                    + " 标注 @OpenApiEndpoint 但映射了非 OpenAPI 路径 " + fullPath);
                            continue;
                        }
                        if (!isOpenApi) {
                            continue;
                        }

                        verifiedOpenApiMethods++;
                        OpenApiAccess access = method.getAnnotation(OpenApiAccess.class);
                        if (access == null) {
                            violations.add(type.getSimpleName() + "#" + method.getName()
                                    + " (" + fullPath + ") 缺少 @OpenApiAccess 注解");
                            continue;
                        }
                        assertNotNull(access.scope(), fullPath + " scope 不能为空");
                        assertNotNull(access.tenantScope(), fullPath + " tenantScope 不能为空");

                        String token = "{" + access.tenantPathVariable() + "}";
                        boolean containsTenantVar = fullPath.contains(token);
                        if (containsTenantVar && access.tenantScope() != OpenApiTenantScopeMode.PATH_TENANT) {
                            violations.add(type.getSimpleName() + "#" + method.getName()
                                    + " (" + fullPath + ") 路径含 " + token + " 但 tenantScope=" + access.tenantScope());
                        }
                        if (!containsTenantVar && access.tenantScope() == OpenApiTenantScopeMode.PATH_TENANT) {
                            violations.add(type.getSimpleName() + "#" + method.getName()
                                    + " (" + fullPath + ") 标注 PATH_TENANT 但路径不含 " + token);
                        }
                    }
                }
            }
        }

        assertEquals(List.of(), violations, "发现 OpenAPI 权限声明违规: " + String.join("; ", violations));
        assertTrue(verifiedOpenApiMethods >= 60,
                "应至少扫描到 60 个 OpenAPI 端点（前两阶段 39 + 第三阶段 21），实际仅扫描到 " + verifiedOpenApiMethods);
    }

    private boolean isProductionController(Class<?> type) {
        if (type.isMemberClass() || type.isAnonymousClass() || type.isLocalClass()) {
            return false;
        }
        if (Modifier.isAbstract(type.getModifiers()) || type.getSimpleName().endsWith("Test")) {
            return false;
        }
        var location = type.getProtectionDomain().getCodeSource() == null
                ? null
                : type.getProtectionDomain().getCodeSource().getLocation();
        if (location == null) {
            return true;
        }
        String path = location.getPath();
        return !path.contains("test-classes");
    }

    private String normalizePath(String base, String sub) {
        String left = base == null ? "" : base.trim();
        String right = sub == null ? "" : sub.trim();
        if (left.isEmpty()) {
            return right.startsWith("/") ? right : "/" + right;
        }
        if (right.isEmpty()) {
            return left;
        }
        if (left.endsWith("/") && right.startsWith("/")) {
            return left + right.substring(1);
        }
        if (!left.endsWith("/") && !right.startsWith("/")) {
            return left + "/" + right;
        }
        return left + right;
    }
}
