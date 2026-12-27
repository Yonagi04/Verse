package com.yonagi.verse.modules.usage.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.AuthTypeEnum;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.apikey.api.ApiKeyLookupPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import com.yonagi.verse.modules.usage.api.UsageBreakdownDimension;
import com.yonagi.verse.modules.usage.api.UsageBreakdownOrder;
import com.yonagi.verse.modules.usage.api.UsageGranularity;
import com.yonagi.verse.modules.usage.api.UsageModelCatalogPort;
import com.yonagi.verse.modules.usage.api.UsageReportingErrorCodeEnum;
import com.yonagi.verse.modules.usage.infra.config.UsageReportingProperties;
import com.yonagi.verse.modules.usage.service.UsageReportAccessPolicy;
import com.yonagi.verse.modules.usage.service.UsageReportService;
import com.yonagi.verse.modules.usage.web.dto.UsageBreakdownRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageDashboardRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageFilterOptionsRespDTO;
import com.yonagi.verse.modules.usage.web.dto.UsageReportRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证用量统计开放平台 5 个 JSON 报表端点、缓存响应深拷贝归一化及 {@link UsageReportAccessPolicy#contributeParameters} 实时角色隔离。
 */
class UsageOpenApiControllerMockMvcTest {

    private UsageReportService usageReportService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        usageReportService = mock(UsageReportService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new TenantOpenApiErrorStatusContributor(),
                new UsageOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new UsageOpenApiController(usageReportService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();
        // 模拟无状态 OpenAPI 上下文（authType == OPENAPI_KEY, role == null）
        UserContextHolder.set(new UserContext()
                .setUserId(100L)
                .setUsername("alice")
                .setAuthType(AuthTypeEnum.OPENAPI_KEY));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void dashboardAndTimeseriesDeepCopyAndNormalizeWithoutMutatingCachedObjects() throws Exception {
        UsageReportRespDTO cachedReport = sampleReport("2026-12-25T00:00", "2026-12-26T00:00",
                "2026-12-25T10:30:45.123", "2026-12-25T08:00");
        UsageDashboardRespDTO cachedDashboard = new UsageDashboardRespDTO();
        cachedDashboard.setToday(cachedReport.getTotal());
        cachedDashboard.setRecent24Hours(cachedReport);
        cachedDashboard.setRecent7Days(cachedReport);
        cachedDashboard.setUpdatedAt("2026-12-25T10:30:45.123");
        cachedDashboard.setDataDelayMinutes(5);
        when(usageReportService.dashboard(any(UserContext.class), eq(2001L))).thenReturn(cachedDashboard);

        mvc.perform(get("/openapi/v1/tenants/2001/usage/dashboard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-25T10:30:45+08:00"))
                .andExpect(jsonPath("$.data.recent24Hours.from").value("2026-12-25T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.recent24Hours.points[0].bucket").value("2026-12-25T08:00:00+08:00"));

        // 原始缓存对象绝不能被原地修改
        assertEquals("2026-12-25T10:30:45.123", cachedDashboard.getUpdatedAt());
        assertEquals("2026-12-25T00:00", cachedReport.getFrom());
        assertEquals("2026-12-25T08:00", cachedReport.getPoints().getFirst().getBucket());

        when(usageReportService.query(any(UserContext.class), eq(2001L), eq(UsageGranularity.HOUR),
                eq(LocalDateTime.of(2026, 12, 25, 10, 0, 0)),
                eq(LocalDateTime.of(2026, 12, 25, 18, 0, 0)),
                eq(301L), eq(401L), eq(501L)))
                .thenReturn(cachedReport);

        mvc.perform(get("/openapi/v1/tenants/2001/usage/timeseries")
                        .param("granularity", "hour")
                        .param("from", "2026-12-25T02:00:00Z")
                        .param("to", "2026-12-25T18:00:00")
                        .param("userId", "301")
                        .param("apiKeyId", "401")
                        .param("serviceId", "501"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.from").value("2026-12-25T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.to").value("2026-12-26T00:00:00+08:00"))
                .andExpect(jsonPath("$.data.points[0].bucket").value("2026-12-25T08:00:00+08:00"));

        assertEquals("2026-12-25T00:00", cachedReport.getFrom());
    }

    @Test
    void overviewBreakdownFiltersAndErrorMappingsWorkAsSpecified() throws Exception {
        UsageReportRespDTO report = sampleReport("2026-12-25T00:00", "2026-12-26T00:00",
                "2026-12-25T10:00:00", "2026-12-25T00:00");
        when(usageReportService.query(any(UserContext.class), eq(2001L), eq(UsageGranularity.DAY),
                eq(LocalDateTime.of(2026, 12, 25, 8, 0, 0)), eq(null), eq(null), eq(null), eq(null)))
                .thenReturn(report);

        mvc.perform(get("/openapi/v1/tenants/2001/usage/overview")
                        .param("from", "2026-12-25T09:00:00+09:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalTokens").value("1500"));

        // 非法时间格式 -> 400 A000951
        mvc.perform(get("/openapi/v1/tenants/2001/usage/overview").param("from", "bad-date"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.RANGE_INVALID.code()));

        // 非法粒度 -> 400 A000950
        mvc.perform(get("/openapi/v1/tenants/2001/usage/timeseries").param("granularity", "year"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.GRANULARITY_INVALID.code()));

        // Breakdown 正常与非法参数
        UsageBreakdownRespDTO breakdown = new UsageBreakdownRespDTO();
        breakdown.setDimension("model");
        breakdown.setOrderBy("totalTokens");
        breakdown.setTotal(report.getTotal());
        breakdown.setItems(List.of());
        when(usageReportService.breakdown(any(UserContext.class), eq(2001L), eq(UsageGranularity.DAY),
                eq(null), eq(null), eq(null), eq(null), eq(null),
                eq(UsageBreakdownDimension.MODEL), eq(UsageBreakdownOrder.TOTAL_TOKENS), eq(10)))
                .thenReturn(breakdown);

        mvc.perform(get("/openapi/v1/tenants/2001/usage/breakdown"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dimension").value("model"));

        mvc.perform(get("/openapi/v1/tenants/2001/usage/breakdown").param("dimension", "unknown"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.DIMENSION_INVALID.code()));

        mvc.perform(get("/openapi/v1/tenants/2001/usage/breakdown").param("orderBy", "bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.FILTER_INVALID.code()));

        // MEMBER 请求 dimension=member -> 403 A000952
        when(usageReportService.breakdown(any(UserContext.class), eq(2001L), eq(UsageGranularity.DAY),
                eq(null), eq(null), eq(null), eq(null), eq(null),
                eq(UsageBreakdownDimension.MEMBER), eq(UsageBreakdownOrder.TOTAL_TOKENS), eq(10)))
                .thenThrow(new ClientException(UsageReportingErrorCodeEnum.PERMISSION_DENIED));
        mvc.perform(get("/openapi/v1/tenants/2001/usage/breakdown").param("dimension", "member"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code()));

        // 不存在/未加入租户 -> 统一归一为 404 B000300 防枚举（与 tenants/api-keys/llm-services/llm-audits 一致）
        when(usageReportService.dashboard(any(UserContext.class), eq(9999L)))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        mvc.perform(get("/openapi/v1/tenants/9999/usage/dashboard"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(TenantErrorCodeEnum.TENANT_NOT_EXIST.code()))
                .andExpect(jsonPath("$.message").value("目标租户不存在或无权访问"));

        // 亚秒级 from/to 统一截断至整秒：正常区间按整秒传给 Service，同秒区间被策略拒绝为 400 A000951
        when(usageReportService.query(any(UserContext.class), eq(2001L), eq(UsageGranularity.HOUR),
                eq(LocalDateTime.of(2026, 12, 25, 10, 0, 0)),
                eq(LocalDateTime.of(2026, 12, 25, 11, 0, 0)),
                eq(null), eq(null), eq(null)))
                .thenReturn(report);
        mvc.perform(get("/openapi/v1/tenants/2001/usage/timeseries")
                        .param("granularity", "hour")
                        .param("from", "2026-12-25T10:00:00.200+08:00")
                        .param("to", "2026-12-25T11:00:00.800+08:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"));

        when(usageReportService.query(any(UserContext.class), eq(2001L), eq(UsageGranularity.HOUR),
                eq(LocalDateTime.of(2026, 12, 25, 10, 0, 0)),
                eq(LocalDateTime.of(2026, 12, 25, 10, 0, 0)),
                eq(null), eq(null), eq(null)))
                .thenThrow(new ClientException(UsageReportingErrorCodeEnum.RANGE_INVALID));
        mvc.perform(get("/openapi/v1/tenants/2001/usage/timeseries")
                        .param("granularity", "hour")
                        .param("from", "2026-12-25T10:00:00.200+08:00")
                        .param("to", "2026-12-25T10:00:00.800+08:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.RANGE_INVALID.code()));

        // Filters + 套餐越窗 403 + 500 安全脱敏
        UsageFilterOptionsRespDTO filters = new UsageFilterOptionsRespDTO();
        filters.setCanReadAll(true);
        filters.setServices(List.of(new UsageFilterOptionsRespDTO.Option("501", "gpt-4o")));
        filters.setApiKeys(List.of());
        filters.setMembers(List.of(new UsageFilterOptionsRespDTO.Option("100", "alice")));
        when(usageReportService.filterOptions(any(UserContext.class), eq(2001L))).thenReturn(filters);

        mvc.perform(get("/openapi/v1/tenants/2001/usage/filters"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canReadAll").value(true))
                .andExpect(jsonPath("$.data.services[0].id").value("501"));

        when(usageReportService.dashboard(any(UserContext.class), eq(2002L)))
                .thenThrow(new ClientException(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED));
        mvc.perform(get("/openapi/v1/tenants/2002/usage/dashboard"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(TenantPlanErrorCodeEnum.PLAN_USAGE_WINDOW_EXCEEDED.code()));

        when(usageReportService.dashboard(any(UserContext.class), eq(2003L)))
                .thenThrow(new ServerException("internal stack trace", UsageReportingErrorCodeEnum.EXPORT_FAILED));
        mvc.perform(get("/openapi/v1/tenants/2003/usage/dashboard"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(UsageReportingErrorCodeEnum.EXPORT_FAILED.code()))
                .andExpect(jsonPath("$.message").value(UsageReportingErrorCodeEnum.EXPORT_FAILED.message()));
    }

    @Test
    void usageAccessPolicyContributeParametersIsolatesStatelessRolesAndFailsClosedOnDbError() {
        TenantMembershipPort membershipPort = mock(TenantMembershipPort.class);
        UsageReportAccessPolicy policy = new UsageReportAccessPolicy(
                membershipPort,
                new UsageReportingProperties(),
                mock(ApiKeyLookupPort.class),
                mock(UsageModelCatalogPort.class));

        // 1. 控制台有角色上下文直接跳过，零额外查询
        List<Object> consoleParams = new ArrayList<>();
        policy.contributeParameters(consoleParams,
                new Object[]{new UserContext().setUserId(100L).setRole("ADMIN"), 2001L});
        assertTrue(consoleParams.isEmpty());
        verifyNoInteractions(membershipPort);

        // 2. 无状态 OpenAPI：ADMIN 与降权后的 MEMBER 产出不同缓存键维度
        UserContext stateless = new UserContext().setUserId(100L);
        when(membershipPort.isUserJoinedTenant(100L, 2001L)).thenReturn(true);
        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("ADMIN");
        List<Object> adminParams = new ArrayList<>();
        policy.contributeParameters(adminParams, new Object[]{stateless, 2001L});

        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("MEMBER");
        List<Object> memberParams = new ArrayList<>();
        policy.contributeParameters(memberParams, new Object[]{stateless, 2001L});

        assertEquals(List.of(Map.of("resolvedRole", "ADMIN")), adminParams);
        assertEquals(List.of(Map.of("resolvedRole", "MEMBER")), memberParams);
        assertNotEquals(adminParams, memberParams);

        // 3. 非成员先判 isUserJoinedTenant=false，绝不调用 getRoleByUserIdAndTenantId，贡献 NONE
        when(membershipPort.isUserJoinedTenant(100L, 9999L)).thenReturn(false);
        List<Object> nonMemberParams = new ArrayList<>();
        policy.contributeParameters(nonMemberParams, new Object[]{stateless, 9999L});
        assertEquals(List.of(Map.of("resolvedRole", "NONE")), nonMemberParams);
        verify(membershipPort, never()).getRoleByUserIdAndTenantId(100L, 9999L);

        // 4. 数据库异常必须原样向上抛出（Fail-Closed）
        when(membershipPort.isUserJoinedTenant(100L, 8888L))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        assertThrows(DataAccessResourceFailureException.class,
                () -> policy.contributeParameters(new ArrayList<>(), new Object[]{stateless, 8888L}));

        // 5. 非成员/不存在租户：OpenAPI 抛出 TENANT_NOT_JOINED（映射 404 B000300），控制台保持 PERMISSION_DENIED（A000952）
        UserContext openApiContext = new UserContext().setUserId(100L).setAuthType(AuthTypeEnum.OPENAPI_KEY);
        ClientException openApiNotJoined = assertThrows(ClientException.class,
                () -> policy.resolveFilter(openApiContext, 9999L, UsageGranularity.DAY,
                        null, null, null, null, null));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), openApiNotJoined.getErrorCode());

        ClientException openApiCheckNotJoined = assertThrows(ClientException.class,
                () -> policy.check(new Object[]{openApiContext, 9999L}));
        assertEquals(TenantErrorCodeEnum.TENANT_NOT_JOINED.code(), openApiCheckNotJoined.getErrorCode());

        UserContext consoleContext = new UserContext().setUserId(100L).setAuthType(AuthTypeEnum.JWT).setRole("MEMBER");
        ClientException consoleNotJoined = assertThrows(ClientException.class,
                () -> policy.resolveFilter(consoleContext, 9999L, UsageGranularity.DAY,
                        null, null, null, null, null));
        assertEquals(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code(), consoleNotJoined.getErrorCode());

        // 6. 截断后同秒区间（from == to）在策略层直接拒绝为 RANGE_INVALID
        when(membershipPort.isUserJoinedTenant(100L, 2001L)).thenReturn(true);
        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("ADMIN");
        LocalDateTime sameSecond = LocalDateTime.of(2026, 12, 25, 10, 0, 0);
        ClientException rangeInvalid = assertThrows(ClientException.class,
                () -> policy.resolveFilter(openApiContext, 2001L, UsageGranularity.HOUR,
                        sameSecond, sameSecond, null, null, null));
        assertEquals(UsageReportingErrorCodeEnum.RANGE_INVALID.code(), rangeInvalid.getErrorCode());

        // 7. contributeParameters 边界早退与空白角色回退、requireRole 上下文角色不匹配/非法角色拒绝
        List<Object> skipped = new ArrayList<>();
        policy.contributeParameters(skipped, null);
        policy.contributeParameters(skipped, new Object[]{stateless});
        policy.contributeParameters(skipped, new Object[]{"not-context", 2001L});
        policy.contributeParameters(skipped, new Object[]{new UserContext(), 2001L});
        policy.contributeParameters(skipped, new Object[]{stateless, "not-long"});
        assertTrue(skipped.isEmpty());

        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("   ");
        List<Object> blankRoleParams = new ArrayList<>();
        policy.contributeParameters(blankRoleParams, new Object[]{stateless, 2001L});
        assertEquals(List.of(Map.of("resolvedRole", "NONE")), blankRoleParams);

        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("INVALID_ROLE");
        assertEquals(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> policy.resolveFilter(openApiContext, 2001L, UsageGranularity.DAY,
                                null, null, null, null, null)).getErrorCode());

        UserContext staleRoleCtx = new UserContext().setUserId(100L).setRole("ADMIN");
        when(membershipPort.getRoleByUserIdAndTenantId(100L, 2001L)).thenReturn("MEMBER");
        assertEquals(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH.code(),
                assertThrows(ClientException.class,
                        () -> policy.resolveFilter(staleRoleCtx, 2001L, UsageGranularity.DAY,
                                null, null, null, null, null)).getErrorCode());

        assertEquals(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> policy.resolveFilter(null, 2001L, UsageGranularity.DAY,
                                null, null, null, null, null)).getErrorCode());
        assertEquals(UsageReportingErrorCodeEnum.PERMISSION_DENIED.code(),
                assertThrows(ClientException.class,
                        () -> policy.resolveFilter(new UserContext(), 2001L, UsageGranularity.DAY,
                                null, null, null, null, null)).getErrorCode());
    }

    private UsageReportRespDTO sampleReport(String from, String to, String updatedAt, String bucket) {
        UsageReportRespDTO.UsageMetrics total = new UsageReportRespDTO.UsageMetrics();
        total.setInputTokens("1000");
        total.setOutputTokens("500");
        total.setTotalTokens("1500");
        total.setRequestCount("3");
        total.setEstimatedCostFen("12");

        UsageReportRespDTO.UsagePoint point = new UsageReportRespDTO.UsagePoint();
        point.setBucket(bucket);
        point.setInputTokens("1000");
        point.setOutputTokens("500");
        point.setTotalTokens("1500");
        point.setRequestCount("3");
        point.setEstimatedCostFen("12");

        UsageReportRespDTO report = new UsageReportRespDTO();
        report.setGranularity("hour");
        report.setFrom(from);
        report.setTo(to);
        report.setUpdatedAt(updatedAt);
        report.setDataDelayMinutes(5);
        report.setTotal(total);
        report.setPoints(List.of(point));
        return report;
    }
}
