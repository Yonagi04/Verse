package com.yonagi.verse.common.web;

import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenApiExceptionHandlerTest {

    private OpenApiHttpStatusMapper mapper;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mapper = new OpenApiHttpStatusMapper(List.of(new TenantOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new SampleOpenApiController())
                .setControllerAdvice(
                        new OpenApiExceptionHandler(mapper),
                        new OpenApiResponseAdvice(),
                        new GlobalExceptionHandler(mapper))
                .build();
    }

    @Test
    void mapsTenantAndGatewayErrorCodesToTrueHttpStatusesAndMasksTenantEnumeration() {
        // 防枚举：TENANT_NOT_EXIST 与 TENANT_NOT_JOINED 统一 404 + 同错误码 B000300 + 同脱敏文案
        var notExist = mapper.resolve(new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST));
        var notJoined = mapper.resolve(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        assertEquals(HttpStatus.NOT_FOUND, notExist.status());
        assertEquals(notExist, notJoined);
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(), notJoined.code());
        assertEquals("目标租户不存在或无权访问", notJoined.message());

        assertEquals(HttpStatus.FORBIDDEN,
                mapper.resolve(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED)).status());
        assertEquals(HttpStatus.FORBIDDEN,
                mapper.resolve(new ClientException(TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP)).status());
        assertEquals(HttpStatus.CONFLICT,
                mapper.resolve(new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH)).status());
        assertEquals(HttpStatus.CONFLICT,
                mapper.resolve(new ClientException(TenantErrorCodeEnum.REQUEST_HAS_BEEN_REVIEWED)).status());
        assertEquals(HttpStatus.CONFLICT,
                mapper.resolve(new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED)).status());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                mapper.resolve(new ClientException(TenantErrorCodeEnum.INVITE_CODE_GENE_PER_DAY_LIMIT)).status());
        assertEquals(HttpStatus.BAD_REQUEST,
                mapper.resolve(new ClientException("未知业务错误", new com.yonagi.verse.common.convention.errorcode.IErrorCode() {
                    @Override
                    public String code() {
                        return "A999999";
                    }

                    @Override
                    public String message() {
                        return "未知业务错误";
                    }
                })).status());
        var serverErr = mapper.resolve(new ServerException("sensitive sql error", BaseErrorCode.SERVICE_ERROR));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, serverErr.status());
        assertEquals(BaseErrorCode.SERVICE_ERROR.message(), serverErr.message());
    }

    @Test
    void returnsRealHttpStatusesAndRequestIdForMatchedAndPreRoutingOpenApiErrors() throws Exception {
        // 200 OK 自动注入 requestId
        mvc.perform(get("/openapi/v1/sample/ok").header("X-Request-Id", "req_test_200"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req_test_200"))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.requestId").value("req_test_200"));

        // 400 validation
        mvc.perform(post("/openapi/v1/sample/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 400 missing param
        mvc.perform(get("/openapi/v1/sample/required"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 404 anti-enumeration masked
        mvc.perform(get("/openapi/v1/sample/not-joined"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_NOT_EXIST.code()))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 405 method not allowed (pre-routing -> GlobalExceptionHandler OpenAPI branch)
        mvc.perform(post("/openapi/v1/sample/ok").servletPath("/openapi/v1/sample/ok"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_METHOD_NOT_ALLOWED.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 415 unsupported media type (pre-routing -> GlobalExceptionHandler OpenAPI branch)
        mvc.perform(post("/openapi/v1/sample/create")
                        .servletPath("/openapi/v1/sample/create")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_SUPPORTED.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 400 malformed JSON body
        mvc.perform(post("/openapi/v1/sample/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 406 Not Acceptable (matched @OpenApiEndpoint controller + Accept: text/plain & application/xml)
        mvc.perform(get("/openapi/v1/sample/ok")
                        .servletPath("/openapi/v1/sample/ok")
                        .accept(MediaType.TEXT_PLAIN))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        mvc.perform(get("/openapi/v1/sample/ok")
                        .servletPath("/openapi/v1/sample/ok")
                        .accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        // 406 Not Acceptable (pre-routing produces=application/json -> GlobalExceptionHandler OpenAPI branch)
        mvc.perform(get("/openapi/v1/sample/json-only")
                        .servletPath("/openapi/v1/sample/json-only")
                        .accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.code").value(OpenApiGatewayErrorCode.OPENAPI_MEDIA_TYPE_NOT_ACCEPTABLE.code()))
                .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    void handlesSecurityHttpStatusConstraintAndFatalExceptionsProperly() throws Exception {
        OpenApiExceptionHandler handler = new OpenApiExceptionHandler(mapper);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/openapi/v1/tenants");

        var authResp = handler.handleAuthentication(req, new BadCredentialsException("bad"));
        assertEquals(HttpStatus.UNAUTHORIZED, authResp.getStatusCode());
        assertEquals(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(), authResp.getBody().getCode());
        assertNotNull(authResp.getBody().getRequestId());

        var deniedResp = handler.handleAccessDenied(req, new AccessDeniedException("denied"));
        assertEquals(HttpStatus.FORBIDDEN, deniedResp.getStatusCode());

        var rseResp = handler.handleResponseStatus(req, new ResponseStatusException(HttpStatus.GONE, "expired resource"));
        assertEquals(HttpStatus.GONE, rseResp.getStatusCode());
        assertEquals("expired resource", rseResp.getBody().getMessage());

        var cvResp = handler.handleConstraintViolation(req, new ConstraintViolationException("bad param", Set.of()));
        assertEquals(HttpStatus.BAD_REQUEST, cvResp.getStatusCode());

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED,
                handler.handleMethodNotSupported(req, new HttpRequestMethodNotSupportedException("PATCH")).getStatusCode());
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                handler.handleMediaTypeNotSupported(req, new HttpMediaTypeNotSupportedException("text/plain")).getStatusCode());
        MockHttpServletResponse notAcceptableResp = new MockHttpServletResponse();
        handler.handleMediaTypeNotAcceptable(req, notAcceptableResp, new HttpMediaTypeNotAcceptableException("nope"));
        assertEquals(HttpStatus.NOT_ACCEPTABLE.value(), notAcceptableResp.getStatus());
        assertNotNull(notAcceptableResp.getHeader(OpenApiRequestIds.HEADER_NAME));
        assertEquals("application/json;charset=UTF-8", notAcceptableResp.getContentType());

        var err500 = handler.handleThrowable(req, new IllegalStateException("internal stack detail"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, err500.getStatusCode());
        assertEquals(BaseErrorCode.SERVICE_ERROR.message(), err500.getBody().getMessage());

        assertThrows(OutOfMemoryError.class, () -> handler.handleThrowable(req, new OutOfMemoryError("fatal")));

        // Defense-in-depth: GlobalExceptionHandler.abstractException preserves real HTTP status + X-Request-Id on /openapi/**
        GlobalExceptionHandler globalHandler = new GlobalExceptionHandler(mapper);
        MockHttpServletRequest openApiReq = new MockHttpServletRequest("GET", "/openapi/v1/tenants/100/members");
        openApiReq.setServletPath("/openapi/v1/tenants/100/members");
        MockHttpServletResponse openApiResp = new MockHttpServletResponse();
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(openApiReq, openApiResp));
        try {
            Result<Void> fallback = globalHandler.abstractException(
                    openApiReq, new ClientException(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT));
            assertEquals(403, openApiResp.getStatus());
            assertNotNull(openApiResp.getHeader(OpenApiRequestIds.HEADER_NAME));
            assertEquals(OpenApiGatewayErrorCode.OPENAPI_SCOPE_INSUFFICIENT.code(), fallback.getCode());
            assertNotNull(fallback.getRequestId());
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @OpenApiEndpoint
    @RestController
    @RequestMapping("/openapi/v1/sample")
    static class SampleOpenApiController {

        @GetMapping("/ok")
        public Result<String> ok() {
            return Results.success("ok");
        }

        @GetMapping(value = "/json-only", produces = MediaType.APPLICATION_JSON_VALUE)
        public Result<String> jsonOnly() {
            return Results.success("json");
        }

        @GetMapping("/required")
        public Result<String> required(@RequestParam String q) {
            return Results.success(q);
        }

        @GetMapping("/not-joined")
        public Result<Void> notJoined() {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }

        @PostMapping("/create")
        public Result<String> create(@RequestBody @Valid SamplePayload payload) {
            return Results.success(payload.name());
        }
    }

    record SamplePayload(@NotBlank(message = "名称不能为空") String name) {
    }
}
