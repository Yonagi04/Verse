package com.yonagi.verse.common.config;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springdoc.core.customizers.PropertyCustomizer;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.method.HandlerMethod;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * OpenAPI 3.0 契约自动增强器：
 * <ul>
 *   <li>从 {@link OpenApiAccess} 提取 Scope、租户作用域、限流分桶并写入 {@code x-verse-*} 扩展字段；</li>
 *   <li>自动归一化 Javadoc 编号前缀并按 Scope 分组映射中文分类标签；</li>
 *   <li>修正 {@code POST} 返回 {@link ResponseEntity} 时的 {@code 201 Created} 响应码；</li>
 *   <li>将 {@link ToStringSerializer} 标注的长整型还原为 JSON {@code string} 类型；</li>
 *   <li>在顶层 OpenAPI 契约中注入权威 Scope 目录、限流阈值与网关错误码清单。</li>
 * </ul>
 */
public class OpenApiSpecCustomizer implements OperationCustomizer, OpenApiCustomizer, PropertyCustomizer {

    static final String SECURITY_SCHEME_NAME = "OpenApiBearerAuth";

    private static final Pattern INDEX_PREFIX_PATTERN = Pattern.compile("^#\\d+\\s*");
    private static final Pattern SENTENCE_SPLIT_PATTERN = Pattern.compile("[（(。；;\\n]");
    private static final int MAX_SUMMARY_LENGTH = 48;

    private static final Map<String, String> GROUP_TAG_NAMES = Map.of(
            "identity", "身份与密钥自检",
            "tenant", "租户管理",
            "apikey", "LLM API Key",
            "usage", "用量与活动统计",
            "llm", "LLM 模型服务",
            "audit", "模型调用审计",
            "budget", "成本预算与预警",
            "notification", "站内通知",
            "billing", "账单与订阅对账"
    );

    private final OpenApiHttpStatusMapper statusMapper;
    private final int readRpm;
    private final int writeRpm;
    private final int windowSeconds;

    public OpenApiSpecCustomizer(OpenApiHttpStatusMapper statusMapper,
                                 int readRpm,
                                 int writeRpm,
                                 int windowSeconds) {
        this.statusMapper = statusMapper;
        this.readRpm = readRpm;
        this.writeRpm = writeRpm;
        this.windowSeconds = windowSeconds;
    }

    @Override
    public Operation customize(Operation operation, HandlerMethod handlerMethod) {
        if (!handlerMethod.getBeanType().isAnnotationPresent(OpenApiEndpoint.class)) {
            return operation;
        }
        OpenApiAccess access = handlerMethod.getMethodAnnotation(OpenApiAccess.class);
        if (access != null) {
            OpenApiScopeEnum scope = access.scope();
            operation.addExtension("x-verse-scope", scope.code());
            operation.addExtension("x-verse-scope-group", scope.group());
            operation.addExtension("x-verse-scope-label", scope.label());
            operation.addExtension("x-verse-scope-write", scope.isWrite());
            operation.addExtension("x-verse-tenant-scope", access.tenantScope().name());
            operation.addExtension("x-verse-rate-bucket", resolveRateBucket(handlerMethod));
            operation.addExtension("x-verse-controller", handlerMethod.getBeanType().getSimpleName());
            assignCategoryTag(operation, handlerMethod, scope);
        }

        normalizeSummaryAndDescription(operation);
        normalizeCreatedResponseStatus(operation, handlerMethod);
        operation.addSecurityItem(new SecurityRequirement().addList(SECURITY_SCHEME_NAME));
        return operation;
    }

    @Override
    public void customise(OpenAPI openApi) {
        List<Map<String, Object>> scopeCatalog = new ArrayList<>();
        for (OpenApiScopeEnum scope : OpenApiScopeEnum.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", scope.code());
            item.put("group", scope.group());
            item.put("label", scope.label());
            item.put("description", scope.description());
            item.put("write", scope.isWrite());
            scopeCatalog.add(item);
        }
        openApi.addExtension("x-verse-scopes", scopeCatalog);

        Map<String, Object> rateLimits = new LinkedHashMap<>();
        rateLimits.put("readRpm", readRpm);
        rateLimits.put("writeRpm", writeRpm);
        rateLimits.put("windowSeconds", windowSeconds);
        openApi.addExtension("x-verse-rate-limits", rateLimits);

        List<Map<String, Object>> gatewayErrors = new ArrayList<>();
        for (OpenApiGatewayErrorCode error : OpenApiGatewayErrorCode.values()) {
            OpenApiHttpStatusMapper.ResolvedError resolved = statusMapper.resolve(error);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", resolved.code());
            item.put("message", resolved.message());
            item.put("httpStatus", resolved.status().value());
            gatewayErrors.add(item);
        }
        openApi.addExtension("x-verse-gateway-errors", gatewayErrors);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public Schema customize(Schema property, AnnotatedType type) {
        if (property == null || type == null) {
            return property;
        }
        if (hasToStringSerializer(type.getCtxAnnotations())) {
            property.setType("string");
            property.setFormat(null);
        }
        return property;
    }

    private void assignCategoryTag(Operation operation, HandlerMethod handlerMethod, OpenApiScopeEnum scope) {
        Tag explicitTag = AnnotatedElementUtils.findMergedAnnotation(handlerMethod.getBeanType(), Tag.class);
        if (explicitTag != null && StringUtils.hasText(explicitTag.name())) {
            operation.setTags(List.of(explicitTag.name().trim()));
            return;
        }
        String controllerName = handlerMethod.getBeanType().getSimpleName();
        operation.setTags(List.of(deriveCategoryTag(controllerName, scope)));
    }

    private String deriveCategoryTag(String controllerName, OpenApiScopeEnum scope) {
        String lower = controllerName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("tenantmember") || lower.startsWith("tenantinvite")
                || lower.startsWith("tenantapproval")) {
            return "租户成员与审批";
        }
        if (lower.startsWith("tenantgovernance")) {
            return "租户设置与套餐";
        }
        if (lower.startsWith("tenantopenapi")) {
            return "租户管理";
        }
        return GROUP_TAG_NAMES.getOrDefault(scope.group(), scope.label());
    }

    private void normalizeSummaryAndDescription(Operation operation) {
        String rawSummary = cleanPrefix(operation.getSummary());
        String rawDescription = cleanPrefix(operation.getDescription());

        if (!StringUtils.hasText(rawSummary) && StringUtils.hasText(rawDescription)) {
            rawSummary = extractShortTitle(rawDescription);
        } else if (StringUtils.hasText(rawSummary) && rawSummary.length() > MAX_SUMMARY_LENGTH) {
            if (!StringUtils.hasText(rawDescription)) {
                rawDescription = rawSummary;
            }
            rawSummary = extractShortTitle(rawSummary);
        }

        if (StringUtils.hasText(rawSummary)) {
            operation.setSummary(rawSummary);
        }
        if (StringUtils.hasText(rawDescription)) {
            operation.setDescription(rawDescription);
        }
    }

    private String cleanPrefix(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        return INDEX_PREFIX_PATTERN.matcher(text.trim()).replaceFirst("").trim();
    }

    private String extractShortTitle(String text) {
        String[] parts = SENTENCE_SPLIT_PATTERN.split(text, 2);
        String head = parts.length > 0 ? parts[0].trim() : text.trim();
        if (head.endsWith("。") || head.endsWith(".")) {
            head = head.substring(0, head.length() - 1).trim();
        }
        return StringUtils.hasText(head) ? head : text.trim();
    }

    private void normalizeCreatedResponseStatus(Operation operation, HandlerMethod handlerMethod) {
        ResponseStatus explicit = AnnotatedElementUtils.findMergedAnnotation(
                handlerMethod.getMethod(), ResponseStatus.class);
        if (explicit != null) {
            moveDefault200Response(operation, String.valueOf(explicit.code().value()));
            return;
        }
        boolean isPost = AnnotatedElementUtils.hasAnnotation(handlerMethod.getMethod(), PostMapping.class);
        if (isPost && ResponseEntity.class.isAssignableFrom(handlerMethod.getMethod().getReturnType())) {
            moveDefault200Response(operation, String.valueOf(HttpStatus.CREATED.value()));
        }
    }

    private void moveDefault200Response(Operation operation, String targetCode) {
        if ("200".equals(targetCode)) {
            return;
        }
        ApiResponses responses = operation.getResponses();
        if (responses == null || responses.containsKey(targetCode)) {
            return;
        }
        ApiResponse okResponse = responses.remove("200");
        if (okResponse != null) {
            responses.addApiResponse(targetCode, okResponse);
        }
    }

    private String resolveRateBucket(HandlerMethod handlerMethod) {
        RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(
                handlerMethod.getMethod(), RequestMapping.class);
        if (mapping == null || mapping.method().length == 0) {
            return "WRITE";
        }
        for (RequestMethod method : mapping.method()) {
            if (method != RequestMethod.GET && method != RequestMethod.HEAD && method != RequestMethod.OPTIONS) {
                return "WRITE";
            }
        }
        return "READ";
    }

    private boolean hasToStringSerializer(Annotation[] annotations) {
        if (annotations == null) {
            return false;
        }
        for (Annotation annotation : annotations) {
            if (annotation instanceof JsonSerialize serialize
                    && ToStringSerializer.class.equals(serialize.using())) {
                return true;
            }
        }
        return false;
    }
}
