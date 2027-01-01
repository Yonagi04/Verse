package com.yonagi.verse.modules.llm.web;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.GlobalExceptionHandler;
import com.yonagi.verse.modules.llm.api.ForwardResult;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.StreamForwardResult;
import com.yonagi.verse.modules.llm.service.InFlightRequestCoalescer;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingAnalyticsService;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingManageService;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingShadowReportService;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteAnalyticsRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteShadowReportRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LlmRoutingControllerTest {

    private LlmRoutingManageService manageService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        manageService = mock(LlmRoutingManageService.class);
        LlmRoutingController controller = new LlmRoutingController(manageService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContextHolder.set(new UserContext().setUserId(1L).setCurrentTenantId(10L).setRole("ADMIN"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void getPolicyUpdatePolicyAndSimulateReturnExpectedContracts() throws Exception {
        LlmRoutePolicyRespDTO resp = new LlmRoutePolicyRespDTO();
        resp.setEntitled(true);
        resp.setGlobalEnabled(true);
        resp.setPolicyId(1234567890123456789L);
        resp.setRouteAlias("auto");
        resp.setEnabled(true);
        resp.setDefaultStrategy("BALANCED");
        resp.setVersion(1L);
        resp.setUpdatedAt("2027-01-01T20:30:15");
        resp.setModels(List.of());
        when(manageService.getPolicy(1L, 10L)).thenReturn(resp);

        mockMvc.perform(get("/api/v1/llm-routing/policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.entitled").value(true))
                .andExpect(jsonPath("$.data.policyId").value("1234567890123456789"))
                .andExpect(jsonPath("$.data.updatedAt").value("2027-01-01T20:30:15"));

        // 无效参数（maxFailoverAttempts=9 超出 1~5）被 Jakarta Validation 拦截
        mockMvc.perform(post("/api/v1/llm-routing/policy/update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "enabled": true,
                                  "defaultStrategy": "BALANCED",
                                  "sessionStickinessEnabled": true,
                                  "stickinessTtlSeconds": 1800,
                                  "maxFailoverAttempts": 9,
                                  "unpricedModelPolicy": "MEDIAN_FALLBACK",
                                  "shadowModeEnabled": false,
                                  "expectedVersion": 0
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000001"));

        LlmRouteSimulateRespDTO simResp = new LlmRouteSimulateRespDTO();
        simResp.setOperation("CHAT_COMPLETIONS");
        simResp.setEffectiveStrategy("COST_FIRST");
        simResp.setComplexityTier("L1_SIMPLE");
        when(manageService.simulate(eq(1L), eq(10L), any())).thenReturn(simResp);

        mockMvc.perform(post("/api/v1/llm-routing/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"你好\",\"strategy\":\"COST_FIRST\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.effectiveStrategy").value("COST_FIRST"));

        // 正常更新策略与单模型画像覆写
        when(manageService.updatePolicy(eq(1L), eq(10L), any())).thenReturn(resp);
        mockMvc.perform(post("/api/v1/llm-routing/policy/update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "enabled": true,
                                  "defaultStrategy": "BALANCED",
                                  "sessionStickinessEnabled": true,
                                  "stickinessTtlSeconds": 1800,
                                  "maxFailoverAttempts": 3,
                                  "unpricedModelPolicy": "MEDIAN_FALLBACK",
                                  "shadowModeEnabled": false,
                                  "expectedVersion": 1
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.defaultStrategy").value("BALANCED"));

        when(manageService.updateModelProfile(eq(1L), eq(10L), eq(101L), any())).thenReturn(Boolean.TRUE);
        mockMvc.perform(post("/api/v1/llm-routing/models/101/profile/update")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participateInAuto": true,
                                  "capabilityTier": 3,
                                  "generalScore": 88,
                                  "reasoningScore": 85,
                                  "codingScore": 90,
                                  "priorityBoost": 5
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data").value(true));

        // 缺少登录态或租户上下文时拒绝访问
        UserContextHolder.clear();
        mockMvc.perform(get("/api/v1/llm-routing/policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A000210"));

        UserContextHolder.set(new UserContext().setUserId(1L));
        mockMvc.perform(get("/api/v1/llm-routing/policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("B000301"));
    }

    @Test
    void forwardControllerMapsRouteHeadersAndSmartRoutingErrorStatuses() {
        LlmForwardService forwardService = mock(LlmForwardService.class);
        LlmForwardController forwardController = new LlmForwardController(forwardService, new InFlightRequestCoalescer());
        UserContextHolder.set(new UserContext().setUserId(1L).setCurrentTenantId(10L).setApiKeyId(99L));

        RouteResponseHeaders headers = new RouteResponseHeaders("auto", "deepseek-chat", "COST_FIRST", "L1_SIMPLE", 3L, 1);
        when(forwardService.chatCompletionWithHeaders(any(), anyString(),
                eq(RouteRequestOptions.of("COST_FIRST", "sess-1")), anyString(), any()))
                .thenReturn(new ForwardResult("{\"model\":\"deepseek-chat\",\"choices\":[]}", headers));

        var syncResp = forwardController.chatCompletion(
                "{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "COST_FIRST", "sess-1");
        assertEquals(200, syncResp.getStatusCode().value());
        assertEquals("auto", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTE_ALIAS));
        assertEquals("deepseek-chat", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTED_MODEL));
        assertEquals("COST_FIRST", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTE_STRATEGY));
        assertEquals("L1_SIMPLE", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTE_COMPLEXITY));
        assertEquals("3", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTE_LATENCY_MS));
        assertEquals("1", syncResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTE_ATTEMPTS));

        // 流式同样返回精确路由响应头
        when(forwardService.chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any()))
                .thenReturn(new StreamForwardResult(
                        Flux.just(ServerSentEvent.builder("[DONE]").build()), headers));
        var streamResp = forwardController.chatCompletion(
                "{\"model\":\"auto\",\"stream\":true,\"messages\":[]}", "COST_FIRST", "sess-1");
        assertEquals(200, streamResp.getStatusCode().value());
        assertEquals("deepseek-chat", streamResp.getHeaders().getFirst(RouteResponseHeaders.HEADER_ROUTED_MODEL));

        // B000801 -> 503；A001809 -> 403；A000811 -> 400
        org.mockito.Mockito.doThrow(new ClientException(LlmForwardErrorCodeEnum.ROUTER_FAILED))
                .when(forwardService).chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any());
        assertEquals(503, forwardController.chatCompletion("{\"model\":\"auto\",\"stream\":true}", null, null)
                .getStatusCode().value());

        org.mockito.Mockito.doThrow(new ClientException(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE))
                .when(forwardService).chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any());
        assertEquals(403, forwardController.chatCompletion("{\"model\":\"auto\",\"stream\":true}", null, null)
                .getStatusCode().value());

        org.mockito.Mockito.doThrow(new ClientException(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID))
                .when(forwardService).chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any());
        assertEquals(400, forwardController.chatCompletion("{\"model\":\"auto:bad\",\"stream\":true}", null, null)
                .getStatusCode().value());

        org.mockito.Mockito.doThrow(new ClientException(LlmForwardErrorCodeEnum.ROUTE_GROUP_NOT_FOUND))
                .when(forwardService).chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any());
        assertEquals(404, forwardController.chatCompletion("{\"model\":\"auto:missing\",\"stream\":true}", null, null)
                .getStatusCode().value());

        org.mockito.Mockito.doThrow(new ClientException(LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED))
                .when(forwardService).chatCompletionStreamWithHeaders(any(), anyString(), any(), anyString(), any());
        assertEquals(400, forwardController.chatCompletion("{\"model\":\"auto:off\",\"stream\":true}", null, null)
                .getStatusCode().value());
    }

    @Test
    void analyticsAndShadowReportEndpointsSerializeSnowflakeIdsAsStrings() throws Exception {
        LlmRoutingAnalyticsService analyticsService = mock(LlmRoutingAnalyticsService.class);
        LlmRoutingShadowReportService shadowService = mock(LlmRoutingShadowReportService.class);
        MockMvc fullMvc = MockMvcBuilders.standaloneSetup(
                        new LlmRoutingController(manageService, analyticsService, shadowService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        UserContextHolder.set(new UserContext().setUserId(1L).setCurrentTenantId(10L));

        LlmRouteAnalyticsRespDTO analytics = new LlmRouteAnalyticsRespDTO();
        analytics.setEntitled(true);
        analytics.setCanReadAll(true);
        LlmRouteAnalyticsRespDTO.Savings savings = new LlmRouteAnalyticsRespDTO.Savings();
        savings.setAvailable(true);
        savings.setBaselineServiceId(900719925474099312L);
        savings.setBaselineModelAlias("claude-sonnet");
        analytics.setSavings(savings);
        when(analyticsService.getAnalytics(any(), eq(10L), any(), any(), any(), any(), any())).thenReturn(analytics);

        fullMvc.perform(get("/api/v1/llm-routing/analytics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.entitled").value(true))
                .andExpect(jsonPath("$.data.savings.baselineServiceId").value("900719925474099312"));

        LlmRouteAnalyticsRespDTO drillResp = new LlmRouteAnalyticsRespDTO();
        drillResp.setEntitled(true);
        drillResp.setSelectedRouteAlias("auto:coding");
        when(analyticsService.getAnalytics(any(), eq(10L), any(), any(), any(), any(), any(), eq("auto:coding")))
                .thenReturn(drillResp);
        fullMvc.perform(get("/api/v1/llm-routing/analytics").param("routeAlias", "auto:coding"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.selectedRouteAlias").value("auto:coding"));

        LlmRouteShadowReportRespDTO shadow = new LlmRouteShadowReportRespDTO();
        shadow.setEntitled(true);
        shadow.setShadowModeEnabled(true);
        LlmRouteShadowReportRespDTO.TransitionItem trans = new LlmRouteShadowReportRespDTO.TransitionItem();
        trans.setOtherBucket(false);
        trans.setActualServiceId(900719925474099312L);
        trans.setShadowServiceId(900719925474099313L);
        shadow.setTopTransitions(List.of(trans));
        when(shadowService.getShadowReport(1L, 10L, 14)).thenReturn(shadow);
        when(shadowService.resetShadowReport(1L, 10L)).thenReturn(Boolean.TRUE);

        fullMvc.perform(get("/api/v1/llm-routing/shadow-report").param("days", "14"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.topTransitions[0].actualServiceId").value("900719925474099312"))
                .andExpect(jsonPath("$.data.topTransitions[0].shadowServiceId").value("900719925474099313"));

        fullMvc.perform(post("/api/v1/llm-routing/shadow-report/reset"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data").value(true));

        // 校验 /simulate 正确序列化分类来源、耗时与 semanticInsight 诊断字段
        com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO sim =
                new com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO();
        sim.setOperation("CHAT_COMPLETIONS");
        sim.setEffectiveStrategy("BALANCED");
        sim.setComplexityTier("L3_COMPLEX");
        sim.setTaskDomain("CODING");
        sim.setClassifierMode("SHADOW_COMPARE");
        sim.setClassificationSource("HEURISTIC");
        sim.setClassifyLatencyMs(8L);
        com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO.SemanticInsightItem insight =
                new com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO.SemanticInsightItem();
        insight.setObservedOnly(Boolean.TRUE);
        insight.setSemanticTier("L4_REASONING");
        insight.setMatchedAnchorCategory("数学证明与公式推导");
        insight.setTopSimilarity(0.84D);
        sim.setSemanticInsight(insight);
        when(manageService.simulate(eq(1L), eq(10L), any())).thenReturn(sim);

        fullMvc.perform(post("/api/v1/llm-routing/simulate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"用拉格朗日乘数法证明柯西不等式\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.classifierMode").value("SHADOW_COMPARE"))
                .andExpect(jsonPath("$.data.classificationSource").value("HEURISTIC"))
                .andExpect(jsonPath("$.data.classifyLatencyMs").value(8))
                .andExpect(jsonPath("$.data.semanticInsight.observedOnly").value(true))
                .andExpect(jsonPath("$.data.semanticInsight.semanticTier").value("L4_REASONING"))
                .andExpect(jsonPath("$.data.semanticInsight.matchedAnchorCategory").value("数学证明与公式推导"));
    }
}
