package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RoutePolicyResolverTest {

    private LlmRoutingProperties properties;
    private RouteCandidateCacheReader cacheReader;
    private RoutePolicyResolver resolver;

    @BeforeEach
    void setUp() {
        properties = new LlmRoutingProperties();
        cacheReader = mock(RouteCandidateCacheReader.class);
        resolver = new RoutePolicyResolver(properties, cacheReader);
    }

    @Test
    void mapsPolicyRowWithClampingDefaultsAndCustomGroupInvariants() {
        properties.setDefaultEnabledForPaidTenants(false);
        RoutePolicyConfig nullDefault = resolver.toPolicyConfig(null);
        assertFalse(nullDefault.enabled());
        assertTrue(nullDefault.defaultGroupEnabled());
        assertEquals(RouteStrategy.BALANCED, nullDefault.defaultStrategy());

        LlmRoutePolicyDO custom = new LlmRoutePolicyDO();
        custom.setPolicyId(88L);
        custom.setRouteAlias(" AUTO:Coding ");
        custom.setDisplayName("代码池");
        custom.setDescription("仅旗舰");
        custom.setEnabled(1);
        custom.setDefaultGroupEnabled(0); // 自定义组恒忽略 defaultGroupEnabled=0
        custom.setShadowModeEnabled(1);   // 自定义组恒强制关闭 shadowModeEnabled
        custom.setDefaultStrategy("UNKNOWN_STRATEGY");
        custom.setMinQualityTier(" l3_complex ");
        custom.setWeightCapability(40);
        custom.setWeightCost(30);
        custom.setWeightLatency(20);
        custom.setWeightAvailability(5); // 权重和=95 != 100，应丢弃自定义权重
        custom.setUnpricedModelPolicy("INVALID");
        custom.setStickinessTtlSeconds(10);   // 低于下限 60 -> 钳位 60
        custom.setMaxFailoverAttempts(99);    // 高于上限 5 -> 钳位 5
        custom.setSessionStickinessEnabled(0);
        custom.setVersion(null);

        RoutePolicyConfig mapped = resolver.toPolicyConfig(custom);
        assertEquals("auto:coding", mapped.routeAlias());
        assertEquals("代码池", mapped.displayName());
        assertEquals("仅旗舰", mapped.description());
        assertTrue(mapped.enabled());
        assertTrue(mapped.defaultGroupEnabled());
        assertFalse(mapped.shadowModeEnabled());
        assertEquals(RouteStrategy.BALANCED, mapped.defaultStrategy());
        assertEquals(ComplexityTier.L3_COMPLEX, mapped.minQualityTier());
        assertNull(mapped.customWeights());
        assertEquals(UnpricedModelPolicy.MEDIAN_FALLBACK, mapped.unpricedModelPolicy());
        assertEquals(60, mapped.stickinessTtlSeconds());
        assertEquals(5, mapped.maxFailoverAttempts());
        assertFalse(mapped.sessionStickinessEnabled());
        assertEquals(0L, mapped.version());

        // 仅允许 L2_MODERATE / L3_COMPLEX
        assertEquals(ComplexityTier.L2_MODERATE, RoutePolicyResolver.parseMinQualityTierOrNull("L2_MODERATE"));
        assertEquals(ComplexityTier.L3_COMPLEX, RoutePolicyResolver.parseMinQualityTierOrNull("l3_complex"));
        assertNull(RoutePolicyResolver.parseMinQualityTierOrNull("L1_SIMPLE"));
        assertNull(RoutePolicyResolver.parseMinQualityTierOrNull("L4_REASONING"));
        assertNull(RoutePolicyResolver.parseMinQualityTierOrNull("  "));
    }

    @Test
    void loadsPoliciesWithLegacyFallbackAndDeterministicAliasOrdering() {
        // 1. loadRoutePolicies 返回 null 时兜底走单行 loadPolicy
        LlmRoutePolicyDO legacyDefault = policyRow(1L, "auto", 1, 1);
        when(cacheReader.loadRoutePolicies(10L)).thenReturn(null);
        when(cacheReader.loadPolicy(10L)).thenReturn(legacyDefault);

        RoutePolicyResolver.TenantPoliciesSnapshot fallback = resolver.loadTenantPolicies(10L);
        assertTrue(fallback.defaultPolicy().enabled());
        assertTrue(fallback.customGroupsByAlias().isEmpty());

        // 2. 多自定义组按别名升序稳定排序
        LlmRoutePolicyDO gZeta = policyRow(3L, "AUTO:Zeta", 1, 1);
        LlmRoutePolicyDO gAlpha = policyRow(2L, "auto:alpha", 1, 1);
        when(cacheReader.loadRoutePolicies(20L)).thenReturn(new RouteCandidateCacheReader.CachedRoutePolicies(List.of(
                new RouteCandidateCacheReader.CachedRouteGroupEntry(gZeta, List.of(202L)),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(legacyDefault, List.of()),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(gAlpha, List.of(201L))
        )));

        RoutePolicyResolver.TenantPoliciesSnapshot multi = resolver.loadTenantPolicies(20L);
        assertEquals(List.of("auto:alpha", "auto:zeta"), new ArrayList<>(multi.customGroupsByAlias().keySet()));
        assertEquals(Set.of(201L), multi.customGroupsByAlias().get("auto:alpha").memberServiceIds());
    }

    @Test
    void enforcesThreeLevelSwitchesAndAllowsDisabledGroupInSimulation() {
        LlmRoutePolicyDO defaultRow = policyRow(1L, "auto", 1, 0);
        LlmRoutePolicyDO disabledCustom = policyRow(2L, "auto:support", 0, 1);
        LlmRoutePolicyDO activeCustom = policyRow(3L, "auto:coding", 1, 1);
        when(cacheReader.loadRoutePolicies(10L)).thenReturn(new RouteCandidateCacheReader.CachedRoutePolicies(List.of(
                new RouteCandidateCacheReader.CachedRouteGroupEntry(defaultRow, List.of()),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(disabledCustom, List.of(101L)),
                new RouteCandidateCacheReader.CachedRouteGroupEntry(activeCustom, List.of(102L))
        )));

        // 默认组停用 -> DEFAULT_GROUP_DISABLED (A000813)
        RoutePolicyResolver.TargetGroupLookup defaultLookup = resolver.resolveTargetGroup(
                10L, RouteAliasResolver.resolve("auto", RouteRequestOptions.EMPTY));
        assertFalse(defaultLookup.isActive());
        assertEquals(RoutePolicyResolver.TargetGroupStatus.DEFAULT_GROUP_DISABLED, defaultLookup.status());
        assertEquals("group_disabled", defaultLookup.metricOutcome());
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_GROUP_DISABLED.code(),
                defaultLookup.toRejectionException().getErrorCode());

        // 自定义组不存在 -> CUSTOM_GROUP_NOT_FOUND (A000812)
        RoutePolicyResolver.TargetGroupLookup missingLookup = resolver.resolveTargetGroup(
                10L, RouteAliasResolver.resolve("auto:missing", RouteRequestOptions.EMPTY));
        assertEquals(RoutePolicyResolver.TargetGroupStatus.CUSTOM_GROUP_NOT_FOUND, missingLookup.status());
        assertEquals("NONE", missingLookup.metricStrategy());
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_GROUP_NOT_FOUND.code(),
                missingLookup.toRejectionException().getErrorCode());

        // 自定义组停用 -> CUSTOM_GROUP_DISABLED (A000813)，但 simulate 允许放行以便上线前调试
        RouteAliasResolver.ResolvedRouteRequest supportReq =
                RouteAliasResolver.resolve("auto:support", RouteRequestOptions.EMPTY);
        RoutePolicyResolver.TargetGroupLookup disabledLookup = resolver.resolveTargetGroup(10L, supportReq);
        assertEquals(RoutePolicyResolver.TargetGroupStatus.CUSTOM_GROUP_DISABLED, disabledLookup.status());
        RoutePolicyResolver.TargetGroupResolution simRes = resolver.resolveForSimulation(10L, supportReq);
        assertEquals(Set.of(101L), simRes.explicitMemberIds());

        // simulate 不存在的自定义组仍抛管理面不存在错误码
        ClientException simMissing = assertThrows(ClientException.class, () -> resolver.resolveForSimulation(
                10L, RouteAliasResolver.resolve("auto:missing", RouteRequestOptions.EMPTY)));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST.code(), simMissing.getErrorCode());

        // 启用中的自定义组放行并返回显式成员
        RoutePolicyResolver.TargetGroupLookup activeLookup = resolver.resolveTargetGroup(
                10L, RouteAliasResolver.resolve("auto:coding", RouteRequestOptions.EMPTY));
        assertTrue(activeLookup.isActive());
        assertEquals(Set.of(102L), activeLookup.toResolution().explicitMemberIds());

        // 关闭二级租户总开关 -> 所有组统一拒绝 SMART_ROUTING_DISABLED (A000810)
        defaultRow.setEnabled(0);
        RoutePolicyResolver.TargetGroupLookup masterOff = resolver.resolveTargetGroup(
                10L, RouteAliasResolver.resolve("auto:coding", RouteRequestOptions.EMPTY));
        assertEquals(RoutePolicyResolver.TargetGroupStatus.MASTER_DISABLED, masterOff.status());
        assertEquals("disabled", masterOff.metricOutcome());
        assertEquals(LlmForwardErrorCodeEnum.SMART_ROUTING_DISABLED.code(),
                masterOff.toRejectionException().getErrorCode());
    }

    @Test
    void enforcesLevelOneOperationGlobalSwitchAndEntitlementGuards() {
        ClientException opEx = assertThrows(ClientException.class,
                () -> resolver.requireSupportedOperation(ModelOperation.EMBEDDINGS));
        assertEquals(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED.code(), opEx.getErrorCode());

        properties.setEnabled(false);
        ClientException globalEx = assertThrows(ClientException.class, resolver::requireGlobalEnabled);
        assertEquals(LlmForwardErrorCodeEnum.ROUTER_FAILED.code(), globalEx.getErrorCode());

        TenantSnapshot free = new TenantSnapshot(10L, "t", "TEAM", TenantPlanTier.FREE,
                1L, 1L, 1, 600, 100_000, 1, 1, 1);
        ClientException planEx = assertThrows(ClientException.class, () -> resolver.requirePlanEntitled(free));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), planEx.getErrorCode());
    }

    private static LlmRoutePolicyDO policyRow(Long id, String alias, int enabled, int defaultGroupEnabled) {
        LlmRoutePolicyDO row = new LlmRoutePolicyDO();
        row.setPolicyId(id);
        row.setTenantId(10L);
        row.setRouteAlias(alias);
        row.setEnabled(enabled);
        row.setDefaultGroupEnabled(defaultGroupEnabled);
        row.setDefaultStrategy("BALANCED");
        row.setSessionStickinessEnabled(1);
        row.setStickinessTtlSeconds(1800);
        row.setMaxFailoverAttempts(3);
        row.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        return row;
    }
}
