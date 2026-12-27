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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.method.HandlerMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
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

    @Test
    void coversCustomizerSummaryTruncationResponseStatusTagInferenceRateBucketsAndConverterEdges() throws Exception {
        // 1. Long summary (>48 chars) with blank description -> preserves full description and extracts short title
        TenantMemberOpenApiController memberCtrl = new TenantMemberOpenApiController();
        Operation longSummaryOp = new Operation()
                .summary("这是一个非常非常非常非常非常非常非常非常非常非常非常非常非常非常非常非常长的接口摘要标题。补充详细说明")
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")));
        customizer.customize(longSummaryOp,
                new HandlerMethod(memberCtrl, TenantMemberOpenApiController.class.getMethod("accepted")));
        assertEquals(List.of("租户成员与审批"), longSummaryOp.getTags());
        assertEquals("这是一个非常非常非常非常非常非常非常非常非常非常非常非常非常非常非常非常长的接口摘要标题",
                longSummaryOp.getSummary());
        assertTrue(longSummaryOp.getDescription().contains("补充详细说明"));
        assertNotNull(longSummaryOp.getResponses().get("202"));
        assertNull(longSummaryOp.getResponses().get("200"));

        // Trailing period stripped; @ResponseStatus(200) and existing target response stay unchanged
        TenantGovernanceOpenApiController govCtrl = new TenantGovernanceOpenApiController();
        Operation govOp = new Operation()
                .description("查询租户套餐详情.")
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")));
        customizer.customize(govOp,
                new HandlerMethod(govCtrl, TenantGovernanceOpenApiController.class.getMethod("headCheck")));
        assertEquals(List.of("租户设置与套餐"), govOp.getTags());
        assertEquals("查询租户套餐详情", govOp.getSummary());
        assertEquals("READ", govOp.getExtensions().get("x-verse-rate-bucket"));
        assertNotNull(govOp.getResponses().get("200"));

        TenantOpenApiController coreCtrl = new TenantOpenApiController();
        Operation optionsOp = new Operation()
                .responses(new ApiResponses()
                        .addApiResponse("200", new ApiResponse().description("OK"))
                        .addApiResponse("201", new ApiResponse().description("Already Created")));
        customizer.customize(optionsOp,
                new HandlerMethod(coreCtrl, TenantOpenApiController.class.getMethod("optionsCheck")));
        assertEquals(List.of("租户管理"), optionsOp.getTags());
        assertEquals("READ", optionsOp.getExtensions().get("x-verse-rate-bucket"));

        Operation noMethodOp = new Operation();
        customizer.customize(noMethodOp,
                new HandlerMethod(coreCtrl, TenantOpenApiController.class.getMethod("anyMethod")));
        assertEquals("WRITE", noMethodOp.getExtensions().get("x-verse-rate-bucket"));

        // Missing @OpenApiAccess on @OpenApiEndpoint skips access extensions
        Operation unannotatedOp = new Operation();
        customizer.customize(unannotatedOp,
                new HandlerMethod(coreCtrl, TenantOpenApiController.class.getMethod("noAccess")));
        assertNull(unannotatedOp.getExtensions());

        // Property customizer null / non-ToStringSerializer pass-through
        assertNull(customizer.customize((Schema<?>) null, (AnnotatedType) null));
        IntegerSchema untouched = new IntegerSchema();
        untouched.setFormat("int64");
        Schema<?> plainRes = customizer.customize(untouched, new AnnotatedType(Long.class).ctxAnnotations(null));
        assertEquals("integer", plainRes.getType());
        Schema<?> nonToString = customizer.customize(untouched,
                new AnnotatedType(Long.class).ctxAnnotations(SamplePlainHolder.class.getDeclaredField("id")
                        .getAnnotations()));
        assertEquals("integer", nonToString.getType());

        // 2. OpenApiSealedModelConverter: Long/generic Collection/inherited field/explicit @JsonSetter/edge cases
        ModelConverters converters = new ModelConverters();
        converters.addConverter(new ModelResolver(
                new ObjectMapper(), OpenApiSpecConfig.createNestedAwareTypeNameResolver()));
        converters.addConverter(new OpenApiSealedModelConverter());

        ResolvedSchema extended = converters.resolveAsResolvedSchema(new AnnotatedType(ExtendedStrictPatch.class));
        @SuppressWarnings("rawtypes")
        Map<String, Schema> props = extended.schema.getProperties();
        assertEquals("integer", props.get("maxTokens").getType());
        assertEquals("int64", props.get("maxTokens").getFormat());
        assertEquals("array", props.get("numbers").getType());
        assertNull(props.get("numbers").getItems().getType());
        assertEquals("string", props.get("inheritedName").getType());

        OpenApiSealedModelConverter directConverter = new OpenApiSealedModelConverter();
        assertNull(directConverter.resolve(null, null, Collections.emptyIterator()));
        assertNull(directConverter.resolve(new AnnotatedType(String.class), null, Collections.emptyIterator()));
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

    @OpenApiEndpoint
    static class TenantMemberOpenApiController {
        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
        @ResponseStatus(HttpStatus.ACCEPTED)
        @PostMapping("/openapi/v1/tenants/{tenantId}/members")
        public Result<String> accepted() {
            return null;
        }
    }

    @OpenApiEndpoint
    static class TenantGovernanceOpenApiController {
        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
        @ResponseStatus(HttpStatus.OK)
        @RequestMapping(value = "/openapi/v1/tenants/{tenantId}/plan", method = RequestMethod.HEAD)
        public Result<String> headCheck() {
            return null;
        }
    }

    @OpenApiEndpoint
    static class TenantOpenApiController {
        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.FILTERED_TENANT_LIST)
        @RequestMapping(value = "/openapi/v1/tenants", method = RequestMethod.OPTIONS)
        public ResponseEntity<Result<String>> optionsCheck() {
            return null;
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
        @RequestMapping("/openapi/v1/tenants/any")
        public Result<String> anyMethod() {
            return null;
        }

        @GetMapping("/openapi/v1/tenants/no-access")
        public Result<String> noAccess() {
            return null;
        }
    }

    static class SamplePlainHolder {
        @SuppressWarnings("unused")
        private Long id;
    }

    static class BasePatch {
        private String inheritedName;

        public String getInheritedName() {
            return inheritedName;
        }
    }

    static class ExtendedStrictPatch extends BasePatch {
        private Long maxTokens;
        private List<Integer> numbers;

        public Long getMaxTokens() {
            return maxTokens;
        }

        public List<Integer> getNumbers() {
            return numbers;
        }

        public String getVirtualProp() {
            return "v";
        }

        @JsonSetter("maxTokens")
        public void assignMaxTokens(JsonNode node) {
            this.maxTokens = node == null ? null : node.longValue();
        }

        @JsonSetter
        public void setNumbers(JsonNode node) {
            this.numbers = List.of();
        }

        @JsonSetter
        public void setInheritedName(JsonNode node) {
            // inherits field from BasePatch
        }

        @JsonSetter
        public void setVirtualProp(JsonNode node) {
            // no backing field -> findField returns null
        }

        public void nonAnnotatedJsonNodeSetter(JsonNode node) {
            // intentionally missing @JsonSetter
        }
    }
}
