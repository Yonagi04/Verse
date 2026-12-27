package com.yonagi.verse.common.security;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.util.LogSanitizer;
import com.yonagi.verse.common.web.OpenApiRequestIds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OpenApiAuthenticationFilterTest {

    private static final String VALID_KEY = "vok_" + "a".repeat(64);
    private static final String LLM_KEY = "sk_" + "b".repeat(64);

    @Test
    void matchesOpenApiRootAndSubpathsOnly() {
        OpenApiAuthenticationFilter filter = new OpenApiAuthenticationFilter(
                mock(OpenApiKeyAuthPort.class), new SimpleMeterRegistry(), true);

        MockHttpServletRequest root = new MockHttpServletRequest("GET", "/openapi");
        root.setServletPath("/openapi");
        assertFalse(filter.shouldNotFilter(root));

        MockHttpServletRequest sub = new MockHttpServletRequest("GET", "/openapi/v1/tenants");
        sub.setServletPath("/openapi/v1/tenants");
        assertFalse(filter.shouldNotFilter(sub));

        MockHttpServletRequest console = new MockHttpServletRequest("GET", "/api/v1/tenants");
        console.setServletPath("/api/v1/tenants");
        assertTrue(filter.shouldNotFilter(console));
    }

    @Test
    void rejectsMissingInvalidPrefixLlmKeyAndJwtWith401WithoutHittingAuthPort() throws Exception {
        OpenApiKeyAuthPort authPort = mock(OpenApiKeyAuthPort.class);
        OpenApiAuthenticationFilter filter = new OpenApiAuthenticationFilter(
                authPort, new SimpleMeterRegistry(), true);

        // Missing token
        MockHttpServletResponse missingResp = new MockHttpServletResponse();
        MockHttpServletRequest missingReq = openApiRequest("GET", "/openapi/v1/tenants", null);
        filter.doFilter(missingReq, missingResp, (req, res) -> {
            throw new AssertionError("should not pass");
        });
        assertEquals(401, missingResp.getStatus());
        JSONObject missingBody = JSON.parseObject(missingResp.getContentAsString());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING.code(), missingBody.getString("code"));
        assertNotNull(missingBody.getString("requestId"));
        assertEquals(missingBody.getString("requestId"), missingResp.getHeader(OpenApiRequestIds.HEADER_NAME));

        // LLM key sk_... rejected with 401
        MockHttpServletResponse llmResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", LLM_KEY), llmResp, (req, res) -> {
            throw new AssertionError("should not pass");
        });
        assertEquals(401, llmResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(),
                JSON.parseObject(llmResp.getContentAsString()).getString("code"));

        // JWT token rejected with 401
        MockHttpServletResponse jwtResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig"),
                jwtResp, (req, res) -> {
                    throw new AssertionError("should not pass");
                });
        assertEquals(401, jwtResp.getStatus());
        verifyNoInteractions(authPort);
        assertNull(MDC.get(OpenApiRequestIds.MDC_KEY));
    }

    @Test
    void populatesStatelessUserContextRateLimitHeadersAndCleansUpOnSuccess() throws Exception {
        OpenApiKeyAuthPort authPort = mock(OpenApiKeyAuthPort.class);
        when(authPort.authenticate(eq(VALID_KEY), eq(false), eq("203.0.113.8")))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.success(
                        501L, 10L, "alice", "vok_aaaaaa",
                        new OpenApiKeyAuthPort.RateLimitInfo(120, 119, 58)));
        OpenApiAuthenticationFilter filter = new OpenApiAuthenticationFilter(
                authPort, new SimpleMeterRegistry(), true);

        MockHttpServletRequest request = openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY);
        request.addHeader("X-Request-Id", "trace_custom_01");
        request.addHeader("X-Forwarded-For", "203.0.113.8, 10.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<UserContext> capturedCtx = new AtomicReference<>();
        AtomicReference<String> capturedMdc = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            capturedCtx.set(UserContextHolder.get());
            capturedMdc.set(MDC.get(OpenApiRequestIds.MDC_KEY));
            assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        };

        filter.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
        assertEquals("trace_custom_01", response.getHeader("X-Request-Id"));
        assertEquals("120", response.getHeader("X-RateLimit-Limit"));
        assertEquals("119", response.getHeader("X-RateLimit-Remaining"));
        assertEquals("58", response.getHeader("X-RateLimit-Reset"));
        assertEquals("trace_custom_01", capturedMdc.get());
        assertNotNull(capturedCtx.get());
        assertEquals(10L, capturedCtx.get().getUserId());
        assertEquals("alice", capturedCtx.get().getUsername());
        assertEquals(AuthTypeEnum.OPENAPI_KEY, capturedCtx.get().getAuthType());
        assertEquals(501L, capturedCtx.get().getOpenApiKeyId());
        assertNull(capturedCtx.get().getCurrentTenantId());
        assertNull(capturedCtx.get().getRole());

        // finally cleanup verified
        assertNull(UserContextHolder.get());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertNull(MDC.get(OpenApiRequestIds.MDC_KEY));
    }

    @Test
    void returns401OnExpired429OnRateLimitAnd503OnDisabledOrUnavailable() throws Exception {
        OpenApiKeyAuthPort authPort = mock(OpenApiKeyAuthPort.class);

        // Disabled switch -> 503
        OpenApiAuthenticationFilter disabledFilter = new OpenApiAuthenticationFilter(
                authPort, new SimpleMeterRegistry(), false);
        MockHttpServletResponse disabledResp = new MockHttpServletResponse();
        disabledFilter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY), disabledResp, (r, s) -> {});
        assertEquals(503, disabledResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_DISABLED.code(),
                JSON.parseObject(disabledResp.getContentAsString()).getString("code"));
        verifyNoInteractions(authPort);

        OpenApiAuthenticationFilter filter = new OpenApiAuthenticationFilter(
                authPort, new SimpleMeterRegistry(), true);

        // Expired -> 401 OPENAPI_KEY_EXPIRED
        when(authPort.authenticate(eq(VALID_KEY), eq(false), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.failure(OpenApiKeyAuthPort.Outcome.EXPIRED, 501L, 10L, "vok_aaaaaa"));
        MockHttpServletResponse expiredResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY), expiredResp, (r, s) -> {});
        assertEquals(401, expiredResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_EXPIRED.code(),
                JSON.parseObject(expiredResp.getContentAsString()).getString("code"));

        // Rate limited -> 429 + Retry-After
        when(authPort.authenticate(eq(VALID_KEY), eq(true), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.rateLimited(
                        501L, 10L, "vok_aaaaaa", new OpenApiKeyAuthPort.RateLimitInfo(60, 0, 42)));
        MockHttpServletResponse limitedResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("POST", "/openapi/v1/tenants", VALID_KEY), limitedResp, (r, s) -> {});
        assertEquals(429, limitedResp.getStatus());
        assertEquals("42", limitedResp.getHeader("Retry-After"));
        assertEquals("0", limitedResp.getHeader("X-RateLimit-Remaining"));
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_RATE_LIMITED.code(),
                JSON.parseObject(limitedResp.getContentAsString()).getString("code"));

        // Infrastructure exception -> 503
        when(authPort.authenticate(eq(VALID_KEY), anyBoolean(), anyString()))
                .thenThrow(new ServerException(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE));
        MockHttpServletResponse unavailResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY), unavailResp, (r, s) -> {});
        assertEquals(503, unavailResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(),
                JSON.parseObject(unavailResp.getContentAsString()).getString("code"));
    }

    @Test
    void handlesUserInactiveInvalidUnavailableNullResultHeadOptionsAndNonBearerAuth() throws Exception {
        OpenApiKeyAuthPort authPort = mock(OpenApiKeyAuthPort.class);
        OpenApiAuthenticationFilter filter = new OpenApiAuthenticationFilter(authPort, null, true);

        // Non-Bearer Authorization header -> 401 OPENAPI_KEY_MISSING
        MockHttpServletRequest basicReq = new MockHttpServletRequest("GET", "/openapi/v1/tenants");
        basicReq.setServletPath("/openapi/v1/tenants");
        basicReq.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        MockHttpServletResponse basicResp = new MockHttpServletResponse();
        filter.doFilter(basicReq, basicResp, (r, s) -> {});
        assertEquals(401, basicResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_MISSING.code(),
                JSON.parseObject(basicResp.getContentAsString()).getString("code"));

        // USER_INACTIVE -> 401 OPENAPI_KEY_INVALID
        when(authPort.authenticate(eq(VALID_KEY), eq(false), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.failure(
                        OpenApiKeyAuthPort.Outcome.USER_INACTIVE, 501L, 10L, "vok_aaaaaa"));
        MockHttpServletResponse inactiveResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("HEAD", "/openapi/v1/tenants", VALID_KEY), inactiveResp, (r, s) -> {});
        assertEquals(401, inactiveResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(),
                JSON.parseObject(inactiveResp.getContentAsString()).getString("code"));

        // INVALID -> 401 OPENAPI_KEY_INVALID (OPTIONS also uses read bucket)
        when(authPort.authenticate(eq(VALID_KEY), eq(false), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.failure(
                        OpenApiKeyAuthPort.Outcome.INVALID, 501L, 10L, "vok_aaaaaa"));
        MockHttpServletResponse invalidResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("OPTIONS", "/openapi/v1/tenants", VALID_KEY), invalidResp, (r, s) -> {});
        assertEquals(401, invalidResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(),
                JSON.parseObject(invalidResp.getContentAsString()).getString("code"));

        // UNAVAILABLE outcome -> 503 OPENAPI_AUTH_UNAVAILABLE
        when(authPort.authenticate(eq(VALID_KEY), eq(true), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.failure(
                        OpenApiKeyAuthPort.Outcome.UNAVAILABLE, 501L, 10L, "vok_aaaaaa"));
        MockHttpServletResponse unavailOutcomeResp = new MockHttpServletResponse();
        MockHttpServletRequest nullMethodReq = openApiRequest(null, "/openapi/v1/tenants", VALID_KEY);
        filter.doFilter(nullMethodReq, unavailOutcomeResp, (r, s) -> {});
        assertEquals(503, unavailOutcomeResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(),
                JSON.parseObject(unavailOutcomeResp.getContentAsString()).getString("code"));

        // null result -> 503 OPENAPI_AUTH_UNAVAILABLE
        when(authPort.authenticate(eq(VALID_KEY), eq(false), anyString())).thenReturn(null);
        MockHttpServletResponse nullResultResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY), nullResultResp, (r, s) -> {});
        assertEquals(503, nullResultResp.getStatus());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_AUTH_UNAVAILABLE.code(),
                JSON.parseObject(nullResultResp.getContentAsString()).getString("code"));

        // RATE_LIMITED with null rateLimitInfo falls back to Retry-After: 60
        when(authPort.authenticate(eq(VALID_KEY), eq(true), anyString()))
                .thenReturn(OpenApiKeyAuthPort.AuthResult.rateLimited(501L, 10L, "vok_aaaaaa", null));
        MockHttpServletResponse rlNullResp = new MockHttpServletResponse();
        filter.doFilter(openApiRequest("DELETE", "/openapi/v1/tenants/1", VALID_KEY), rlNullResp, (r, s) -> {});
        assertEquals(429, rlNullResp.getStatus());
        assertEquals("60", rlNullResp.getHeader("Retry-After"));
    }

    @Test
    void openApiPathsAndScopeEnumCoverNullBlankAndContextPathBranches() {
        assertFalse(OpenApiPaths.isOpenApiPath((jakarta.servlet.http.HttpServletRequest) null));
        assertFalse(OpenApiPaths.isOpenApiPath((String) null));
        assertTrue(OpenApiPaths.isOpenApiPath(OpenApiPaths.PREFIX));
        assertTrue(OpenApiPaths.isOpenApiPath("/openapi/v1/tenants"));
        assertFalse(OpenApiPaths.isConsoleKeyPath(null));
        assertTrue(OpenApiPaths.isConsoleKeyPath(OpenApiPaths.CONSOLE_KEY_PREFIX));
        assertTrue(OpenApiPaths.isConsoleKeyPath("/api/v1/openapi-keys/123"));
        assertFalse(OpenApiPaths.isOpenApiKeyToken(null));

        MockHttpServletRequest withCtx = new MockHttpServletRequest("GET", "/app/openapi/v1/tenants");
        withCtx.setContextPath("/app");
        assertTrue(OpenApiPaths.isOpenApiPath(withCtx));

        MockHttpServletRequest blankUri = new MockHttpServletRequest("GET", "");
        assertFalse(OpenApiPaths.isOpenApiPath(blankUri));

        assertNull(OpenApiScopeEnum.fromCode(null));
        assertNull(OpenApiScopeEnum.fromCode("unknown:scope"));

        // LogSanitizer strips CR/LF and handles null safely
        assertEquals("null", LogSanitizer.sanitize(null));
        assertEquals("/openapi/v1/tenants", LogSanitizer.sanitize("/openapi/v1/tenants"));
        assertEquals("line1_line2__line3", LogSanitizer.sanitize("line1\nline2\r\nline3"));

        // OpenApiRequestIds rejects invalid pre-set request attribute and falls back to valid header or generated ID
        MockHttpServletRequest poisonedAttrReq = new MockHttpServletRequest("GET", "/openapi/v1/tenants");
        poisonedAttrReq.setAttribute(OpenApiRequestIds.REQUEST_ATTR, "bad\nid");
        poisonedAttrReq.addHeader(OpenApiRequestIds.HEADER_NAME, "safe_req_01");
        assertEquals("safe_req_01", OpenApiRequestIds.resolveOrCreate(poisonedAttrReq));

        MockHttpServletRequest poisonedBothReq = new MockHttpServletRequest("GET", "/openapi/v1/tenants");
        poisonedBothReq.setAttribute(OpenApiRequestIds.REQUEST_ATTR, "bad\r\nid");
        poisonedBothReq.addHeader(OpenApiRequestIds.HEADER_NAME, "also\ninvalid");
        String generated = OpenApiRequestIds.resolveOrCreate(poisonedBothReq);
        assertTrue(OpenApiRequestIds.isValid(generated));
        assertTrue(generated.startsWith("req_"));
    }

    @Test
    void jwtFilterRejectsOpenApiKeyOnConsolePathSkipsOpenApiPathAndSkipsTenantForConsoleKeyPath() throws Exception {
        SessionAuthPort sessions = mock(SessionAuthPort.class);
        TenantContextPort tenantContext = mock(TenantContextPort.class);
        ScopedSessionAuthPort scoped = mock(ScopedSessionAuthPort.class);
        JwtAuthenticationFilter jwtFilter = new JwtAuthenticationFilter(sessions, tenantContext, scoped);

        // Skips /openapi and /openapi/v1/tenants
        MockHttpServletRequest openApiRoot = openApiRequest("GET", "/openapi", VALID_KEY);
        assertTrue(jwtFilter.shouldNotFilter(openApiRoot));
        MockHttpServletRequest openApiSub = openApiRequest("GET", "/openapi/v1/tenants", VALID_KEY);
        assertTrue(jwtFilter.shouldNotFilter(openApiSub));

        // Skips GET /api/v1/openapi-docs/spec (public OpenAPI spec) but never skips non-GET
        MockHttpServletRequest specGet = new MockHttpServletRequest("GET", OpenApiPaths.SPEC_PATH);
        specGet.setServletPath(OpenApiPaths.SPEC_PATH);
        assertTrue(jwtFilter.shouldNotFilter(specGet));
        MockHttpServletRequest specPost = new MockHttpServletRequest("POST", OpenApiPaths.SPEC_PATH);
        specPost.setServletPath(OpenApiPaths.SPEC_PATH);
        assertFalse(jwtFilter.shouldNotFilter(specPost));

        // OpenAPI Key calling console /api/v1/tenants -> fast 401 without touching sessions
        MockHttpServletRequest consoleWithOpenApiKey = new MockHttpServletRequest("GET", "/api/v1/tenants");
        consoleWithOpenApiKey.setServletPath("/api/v1/tenants");
        consoleWithOpenApiKey.addHeader("Authorization", "Bearer " + VALID_KEY);
        MockHttpServletResponse consoleResp = new MockHttpServletResponse();
        jwtFilter.doFilterInternal(consoleWithOpenApiKey, consoleResp, (r, s) -> {
            throw new AssertionError("must not pass");
        });
        assertEquals(401, consoleResp.getStatus());
        assertEquals(BaseErrorCode.TOKEN_INVALID.code(),
                JSON.parseObject(consoleResp.getContentAsString()).getString("code"));
        verifyNoInteractions(sessions, tenantContext);

        // Console /api/v1/openapi-keys is account-scoped (does not invoke resolveActiveTenant)
        when(sessions.authenticateSession("valid-jwt"))
                .thenReturn(new AuthenticatedSession(10L, "alice", "sess-1", "hash-1", System.currentTimeMillis() + 60_000L));
        MockHttpServletRequest keyManageReq = new MockHttpServletRequest("GET", "/api/v1/openapi-keys");
        keyManageReq.setServletPath("/api/v1/openapi-keys");
        keyManageReq.addHeader("Authorization", "Bearer valid-jwt");
        AtomicBoolean passed = new AtomicBoolean(false);
        jwtFilter.doFilterInternal(keyManageReq, new MockHttpServletResponse(), (r, s) -> {
            passed.set(true);
            assertEquals(AuthTypeEnum.JWT, UserContextHolder.get().getAuthType());
            assertNull(UserContextHolder.get().getCurrentTenantId());
        });
        assertTrue(passed.get());
        verify(sessions).authenticateSession("valid-jwt");
        verifyNoInteractions(tenantContext);
    }

    private static MockHttpServletRequest openApiRequest(String method, String path, String bearerToken) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        if (bearerToken != null) {
            request.addHeader("Authorization", "Bearer " + bearerToken);
        }
        return request;
    }
}
