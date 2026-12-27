package com.yonagi.verse.common.security;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenApiAuthorizationInterceptorTest {

    private SimpleMeterRegistry meterRegistry;
    private OpenApiAuthorizationInterceptor interceptor;
    private AtomicInteger controllerInvocations;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        interceptor = new OpenApiAuthorizationInterceptor(meterRegistry);
        controllerInvocations = new AtomicInteger();
        mvc = MockMvcBuilders.standaloneSetup(new TestOpenApiController(controllerInvocations))
                .addInterceptors(interceptor)
                .setControllerAdvice(new OpenApiExceptionHandler(new OpenApiHttpStatusMapper(List.of())))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void nonHandlerMethodPassesThroughWithoutThrowing() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/openapi/v1/not-found");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
    }

    @Test
    void rejectsMissingOrNonOpenApiContextWith401() throws Exception {
        UserContextHolder.clear();
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        UserContextHolder.set(new UserContext().setUserId(10L).setAuthType(AuthTypeEnum.JWT));
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code()));

        assertEquals(0, controllerInvocations.get());
        assertEquals(2.0, meterRegistry.counter("verse.openapi.authz.total", "outcome", "unauthenticated").count());
    }

    @Test
    void failsClosedWith500WhenHandlerLacksOpenApiAccessAnnotation() throws Exception {
        setOpenApiUser(true, null, null);

        mvc.perform(get("/openapi/v1/unannotated"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.SERVICE_ERROR.code()));

        assertEquals(0, controllerInvocations.get());
        assertEquals(1.0, meterRegistry.counter("verse.openapi.authz.total", "outcome", "misconfigured").count());
    }

    @Test
    void enforcesScopesAndLegacyFullAccessCompatibility() throws Exception {
        // Legacy full access -> allowed
        setOpenApiUser(true, null, null);
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("members:100"));

        // Scoped key missing tenant:read -> 403 A002308 without reaching controller
        setOpenApiUser(false, Set.of(OpenApiScopeEnum.USAGE_READ.code()), null);
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isForbidden())
                .andExpect(header().exists(OpenApiRequestIds.HEADER_NAME))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT.code()));

        // Scoped key granting tenant:read -> allowed
        setOpenApiUser(false, Set.of(OpenApiScopeEnum.TENANT_READ.code()), null);
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("members:100"));

        assertEquals(2, controllerInvocations.get());
        assertEquals(1.0, meterRegistry.counter("verse.openapi.authz.total", "outcome", "scope_denied").count());
    }

    @Test
    void enforcesTenantAllowlistAcrossAllFiveTenantScopeModes() throws Exception {
        Set<String> allNeededScopes = Set.of(
                OpenApiScopeEnum.IDENTITY_READ.code(),
                OpenApiScopeEnum.TENANT_READ.code(),
                OpenApiScopeEnum.TENANT_WRITE.code(),
                OpenApiScopeEnum.LLM_READ.code());
        setOpenApiUser(false, allNeededScopes, Set.of(100L));

        // PATH_TENANT in allowlist -> 200
        mvc.perform(get("/openapi/v1/tenants/100/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("members:100"));

        // PATH_TENANT outside allowlist -> 403 A002309 without reaching controller
        mvc.perform(get("/openapi/v1/tenants/200/members"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_TENANT_NOT_ALLOWED.code()));

        // PATH_TENANT non-numeric tenantId -> 400
        mvc.perform(get("/openapi/v1/tenants/not-a-num/members"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()));

        // ACCOUNT_UNSCOPED with allowlisted key -> 403 A002309
        mvc.perform(post("/openapi/v1/tenants"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_TENANT_NOT_ALLOWED.code()));

        // KEY_SELF, GLOBAL_CATALOG, FILTERED_TENANT_LIST allowed even with tenant allowlist
        mvc.perform(get("/openapi/v1/users/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("me"));
        mvc.perform(get("/openapi/v1/llm/tags"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("tags"));
        mvc.perform(get("/openapi/v1/tenants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("tenants"));

        // Unrestricted key (allowedTenantIds == null) allowed on ACCOUNT_UNSCOPED
        setOpenApiUser(false, allNeededScopes, null);
        mvc.perform(post("/openapi/v1/tenants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("created"));

        assertEquals(5, controllerInvocations.get());
        assertEquals(1.0, meterRegistry.counter("verse.openapi.authz.total", "outcome", "tenant_denied").count());
        assertEquals(1.0, meterRegistry.counter("verse.openapi.authz.total", "outcome", "tenant_scope_restricted").count());
    }

    @Test
    void rejectsNullUserIdNullScopesAndMalformedOrMissingPathVariables() throws Exception {
        OpenApiAuthorizationInterceptor noMetricsInterceptor = new OpenApiAuthorizationInterceptor(null);
        org.springframework.web.method.HandlerMethod membersHandler = new org.springframework.web.method.HandlerMethod(
                new TestOpenApiController(controllerInvocations),
                TestOpenApiController.class.getMethod("members", Long.class));

        // Null userId in OPENAPI_KEY context -> 401
        UserContextHolder.set(new UserContext().setAuthType(AuthTypeEnum.OPENAPI_KEY));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/openapi/v1/tenants/100/members");
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(),
                assertThrows(ClientException.class,
                        () -> noMetricsInterceptor.preHandle(req, new MockHttpServletResponse(), membersHandler))
                        .getErrorCode());

        // Scoped key with null grantedScopes -> 403 OPENAPI_SCOPE_INSUFFICIENT
        setOpenApiUser(false, null, Set.of(100L));
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT.code(),
                assertThrows(ClientException.class,
                        () -> noMetricsInterceptor.preHandle(req, new MockHttpServletResponse(), membersHandler))
                        .getErrorCode());

        // Missing URI_TEMPLATE_VARIABLES_ATTRIBUTE -> 400
        setOpenApiUser(false, Set.of(OpenApiScopeEnum.TENANT_READ.code()), Set.of(100L));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> noMetricsInterceptor.preHandle(req, new MockHttpServletResponse(), membersHandler))
                        .getErrorCode());

        // Non-String variable and non-positive tenantId -> 400
        req.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                Map.of("tenantId", 100L));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> noMetricsInterceptor.preHandle(req, new MockHttpServletResponse(), membersHandler))
                        .getErrorCode());

        req.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                Map.of("tenantId", "0"));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class,
                        () -> noMetricsInterceptor.preHandle(req, new MockHttpServletResponse(), membersHandler))
                        .getErrorCode());
    }

    private void setOpenApiUser(boolean legacyFullAccess, Set<String> scopes, Set<Long> allowedTenants) {
        UserContextHolder.set(new UserContext()
                .setUserId(42L)
                .setUsername("alice")
                .setAuthType(AuthTypeEnum.OPENAPI_KEY)
                .setOpenApiKeyId(9001L)
                .setOpenApiLegacyFullAccess(legacyFullAccess)
                .setOpenApiScopes(scopes)
                .setOpenApiAllowedTenantIds(allowedTenants));
    }

    @OpenApiEndpoint
    @RestController
    @RequestMapping("/openapi/v1")
    static class TestOpenApiController {

        private final AtomicInteger counter;

        TestOpenApiController(AtomicInteger counter) {
            this.counter = counter;
        }

        @GetMapping("/unannotated")
        public Result<String> unannotated() {
            counter.incrementAndGet();
            return Results.success("nope");
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
        @GetMapping("/tenants/{tenantId}/members")
        public Result<String> members(@PathVariable Long tenantId) {
            counter.incrementAndGet();
            return Results.success("members:" + tenantId);
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_WRITE, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
        @PostMapping("/tenants")
        public Result<String> createTenant() {
            counter.incrementAndGet();
            return Results.success("created");
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.IDENTITY_READ, tenantScope = OpenApiTenantScopeMode.KEY_SELF)
        @GetMapping("/users/me")
        public Result<String> me() {
            counter.incrementAndGet();
            return Results.success("me");
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.LLM_READ, tenantScope = OpenApiTenantScopeMode.GLOBAL_CATALOG)
        @GetMapping("/llm/tags")
        public Result<String> tags() {
            counter.incrementAndGet();
            return Results.success("tags");
        }

        @OpenApiAccess(scope = OpenApiScopeEnum.TENANT_READ, tenantScope = OpenApiTenantScopeMode.FILTERED_TENANT_LIST)
        @GetMapping("/tenants")
        public Result<String> tenants() {
            counter.incrementAndGet();
            return Results.success("tenants");
        }
    }
}
