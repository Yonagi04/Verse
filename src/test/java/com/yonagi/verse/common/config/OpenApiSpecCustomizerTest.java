package com.yonagi.verse.common.config;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.method.HandlerMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiSpecCustomizerTest {

    private final OpenApiSpecCustomizer customizer = new OpenApiSpecCustomizer(
            new OpenApiHttpStatusMapper(List.of()), 120, 60, 60);

    @Test
    void enrichesOperationWithAccessExtensionsChineseTagSummaryAndCreatedStatus() throws Exception {
        SampleTenantOpenApiController controller = new SampleTenantOpenApiController();
        Method createMethod = SampleTenantOpenApiController.class.getMethod("create");
        Operation createOp = new Operation()
                .description("#2 创建新的团队租户（返回新建 tenantId，不修改浏览器活跃租户）。")
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")));

        customizer.customize(createOp, new HandlerMethod(controller, createMethod));

        assertEquals("tenant:write", createOp.getExtensions().get("x-verse-scope"));
        assertEquals("tenant", createOp.getExtensions().get("x-verse-scope-group"));
        assertEquals(true, createOp.getExtensions().get("x-verse-scope-write"));
        assertEquals("ACCOUNT_UNSCOPED", createOp.getExtensions().get("x-verse-tenant-scope"));
        assertEquals("WRITE", createOp.getExtensions().get("x-verse-rate-bucket"));
        assertEquals(List.of("租户管理"), createOp.getTags());
        assertEquals("创建新的团队租户", createOp.getSummary());
        assertEquals("创建新的团队租户（返回新建 tenantId，不修改浏览器活跃租户）。", createOp.getDescription());
        assertNotNull(createOp.getResponses().get("201"));
        assertNull(createOp.getResponses().get("200"));
        assertEquals(1, createOp.getSecurity().size());

        Method readMethod = SampleTenantOpenApiController.class.getMethod("read");
        Operation readOp = new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")));
        customizer.customize(readOp, new HandlerMethod(controller, readMethod));
        assertEquals("READ", readOp.getExtensions().get("x-verse-rate-bucket"));
        assertNotNull(readOp.getResponses().get("200"));
    }

    @Test
    void respectsExplicitTagAnnotationAndSkipsNonOpenApiControllers() throws Exception {
        ExplicitTaggedOpenApiController tagged = new ExplicitTaggedOpenApiController();
        Operation taggedOp = new Operation();
        Method taggedGet = ExplicitTaggedOpenApiController.class.getMethod("get");
        customizer.customize(taggedOp, new HandlerMethod(tagged, taggedGet));
        assertEquals(List.of("自定义分组"), taggedOp.getTags());

        InternalConsoleController internal = new InternalConsoleController();
        Operation internalOp = new Operation();
        Method internalPing = InternalConsoleController.class.getMethod("ping");
        customizer.customize(internalOp, new HandlerMethod(internal, internalPing));
        assertNull(internalOp.getExtensions());
    }

    @Test
    @SuppressWarnings("unchecked")
    void injectsGlobalScopesRateLimitsAndGatewayErrors() {
        OpenAPI openApi = new OpenAPI();
        customizer.customise(openApi);

        List<Map<String, Object>> scopes = (List<Map<String, Object>>) openApi.getExtensions().get("x-verse-scopes");
        assertEquals(OpenApiScopeEnum.values().length, scopes.size());

        Map<String, Object> rateLimits = (Map<String, Object>) openApi.getExtensions().get("x-verse-rate-limits");
        assertEquals(120, rateLimits.get("readRpm"));
        assertEquals(60, rateLimits.get("writeRpm"));
        assertEquals(60, rateLimits.get("windowSeconds"));

        List<Map<String, Object>> gatewayErrors =
                (List<Map<String, Object>>) openApi.getExtensions().get("x-verse-gateway-errors");
        assertEquals(OpenApiGatewayErrorCode.values().length, gatewayErrors.size());
        assertTrue(gatewayErrors.stream().anyMatch(
                e -> "A002308".equals(e.get("code")) && Integer.valueOf(403).equals(e.get("httpStatus"))));
    }

    @Test
    void convertsToStringSerializerPropertyToStringSchema() throws Exception {
        Field field = SampleToStringHolder.class.getDeclaredField("pricingId");
        Annotation[] annotations = field.getAnnotations();
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat("int64");

        Schema<?> result = customizer.customize(schema, new AnnotatedType(Long.class).ctxAnnotations(annotations));
        assertEquals("string", result.getType());
        assertNull(result.getFormat());
    }

    @Test
    void expandsSealedInterfaceToOneOfAndRefinesJsonNodeSetterDto() {
        ModelConverters converters = new ModelConverters();
        converters.addConverter(new ModelResolver(
                new ObjectMapper(), OpenApiSpecConfig.createNestedAwareTypeNameResolver()));
        converters.addConverter(new OpenApiSealedModelConverter());

        ResolvedSchema sealedResolved =
                converters.resolveAsResolvedSchema(new AnnotatedType(SamplePolymorphicView.class));
        assertInstanceOf(ComposedSchema.class, sealedResolved.schema);
        ComposedSchema composed = (ComposedSchema) sealedResolved.schema;
        assertEquals(2, composed.getOneOf().size());
        assertTrue(sealedResolved.referencedSchemas.containsKey("OpenApiSpecCustomizerTest_FullView"));
        assertTrue(sealedResolved.referencedSchemas.containsKey("OpenApiSpecCustomizerTest_SummaryView"));

        ResolvedSchema patchResolved = converters.resolveAsResolvedSchema(new AnnotatedType(SampleStrictPatch.class));
        @SuppressWarnings("rawtypes")
        Map<String, Schema> props = patchResolved.schema.getProperties();
        assertNotNull(props);
        assertEquals("boolean", props.get("enabled").getType());
        assertEquals("string", props.get("dailyLimitFen").getType());
        assertEquals("integer", props.get("thresholdPercent").getType());
        assertEquals("array", props.get("channels").getType());
        assertEquals("string", props.get("channels").getItems().getType());
    }

    @OpenApiEndpoint
    static class SampleTenantOpenApiController {

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
        @PostMapping("/openapi/v1/tenants")
        public ResponseEntity<Result<String>> create() {
            return ResponseEntity.status(201).build();
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.FILTERED_TENANT_LIST)
        @GetMapping("/openapi/v1/tenants")
        public Result<String> read() {
            return null;
        }
    }

    @OpenApiEndpoint
    @Tag(name = "自定义分组")
    static class ExplicitTaggedOpenApiController {

        @OpenApiAccess(scope = OpenApiScopeEnum.IDENTITY_READ, tenantScope = OpenApiTenantScopeMode.KEY_SELF)
        @GetMapping("/openapi/v1/custom")
        public Result<String> get() {
            return null;
        }
    }

    static class InternalConsoleController {

        @GetMapping("/api/v1/internal")
        public String ping() {
            return "ok";
        }
    }

    static class SampleToStringHolder {
        @JsonSerialize(using = ToStringSerializer.class)
        private Long pricingId;
    }

    sealed interface SamplePolymorphicView permits FullView, SummaryView {
    }

    record FullView(String id, String amountFen) implements SamplePolymorphicView {
    }

    record SummaryView(String id, String state) implements SamplePolymorphicView {
    }

    static class SampleStrictPatch {
        private Boolean enabled;
        private String dailyLimitFen;
        private Integer thresholdPercent;
        private List<String> channels;

        public Boolean getEnabled() {
            return enabled;
        }

        public String getDailyLimitFen() {
            return dailyLimitFen;
        }

        public Integer getThresholdPercent() {
            return thresholdPercent;
        }

        public List<String> getChannels() {
            return channels;
        }

        @JsonSetter
        public void setEnabled(JsonNode node) {
            this.enabled = node != null && node.booleanValue();
        }

        @JsonSetter
        public void setDailyLimitFen(JsonNode node) {
            this.dailyLimitFen = node == null ? null : node.textValue();
        }

        @JsonSetter
        public void setThresholdPercent(JsonNode node) {
            this.thresholdPercent = node == null ? null : node.intValue();
        }

        @JsonSetter
        public void setChannels(JsonNode node) {
            this.channels = List.of();
        }
    }
}
