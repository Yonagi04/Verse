package com.yonagi.verse.modules.llm.service.routing;

import com.yonagi.verse.modules.llm.api.LlmRoutingReadPort.VirtualRouteModelOption;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LlmRoutingReadAdapterTest {

    private LlmRoutingProperties properties;
    private TenantAccessPort tenantAccess;
    private RoutePolicyResolver policyResolver;
    private RouteCandidateCacheReader cacheReader;
    private LlmServiceMapper serviceMapper;
    private LlmRoutingReadAdapter adapter;

    @BeforeEach
    void setUp() {
        properties = new LlmRoutingProperties();
        tenantAccess = mock(TenantAccessPort.class);
        policyResolver = mock(RoutePolicyResolver.class);
        cacheReader = mock(RouteCandidateCacheReader.class);
        serviceMapper = mock(LlmServiceMapper.class);
        adapter = new LlmRoutingReadAdapter(properties, tenantAccess, policyResolver, cacheReader, serviceMapper);
    }

    @Test
    void aggregatesUnionCapabilitiesWhileFilteringNonCallableOptedOutAndDisallowedProtocols() {
        Long tenantId = 200L;
        when(tenantAccess.requireActiveTenant(tenantId)).thenReturn(snapshot(tenantId, TenantPlanTier.STANDARD));
        when(policyResolver.resolvePolicy(tenantId)).thenReturn(new RoutePolicyConfig(
                true, RouteStrategy.COST_FIRST, null, true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, false, 1L, true));

        // 1. 合格候选 A：OpenAI，temperature=[0.2, 2.0]，无 topP，maxTokens=4096，context=64000，system=false
        LlmServiceDO svcA = service(101L, "openai-a", 64000L,
                "{\"playground\":{\"system\":false,\"temperature\":{\"min\":0.2,\"max\":2.0},\"maxTokens\":4096}}");
        // 2. 合格候选 B：Anthropic（adapterMax=1.0），temperature=[0.0, 2.0]->[0.0, 1.0]，topP=[0.1, 0.9]，maxTokens=8192，context=200000，system=true
        LlmServiceDO svcB = service(102L, "anthropic-b", 200000L,
                "{\"playground\":{\"system\":true,\"temperature\":{\"min\":0.0,\"max\":2.0},\"topP\":{\"min\":0.1,\"max\":0.9},\"maxTokens\":8192}}");
        // 3. 退出智能路由（participateInAuto=false）：超大窗口 999999 不得进入聚合
        LlmServiceDO svcOptOut = service(103L, "opted-out", 999999L,
                "{\"playground\":{\"maxTokens\":65536}}");
        // 4. 不可调用（不在 selectCallableServiceIds 中）：超大窗口 888888 不得进入聚合
        LlmServiceDO svcUncallable = service(104L, "uncallable", 888888L,
                "{\"playground\":{\"topP\":{\"min\":0.0,\"max\":1.0}}}");
        // 5. 仅绑定 EMBEDDINGS，未绑定 CHAT_COMPLETIONS：不得进入聚合
        LlmServiceDO svcEmbed = service(105L, "embed-only", 777777L,
                "{\"playground\":{\"maxTokens\":32768}}");
        // 6. STANDARD 方案不允许的原生协议（BEDROCK_CONVERSE 仅尊享版允许）：不得进入聚合
        LlmServiceDO svcBedrock = service(106L, "bedrock-premium", 500000L,
                "{\"playground\":{\"topP\":{\"min\":0.0,\"max\":1.0},\"maxTokens\":16384}}");

        when(cacheReader.loadCandidatePool(tenantId)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(svcA, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true),
                entry(svcB, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.ANTHROPIC_MESSAGES, true),
                entry(svcOptOut, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, false),
                entry(svcUncallable, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT, true),
                entry(svcEmbed, ModelOperation.EMBEDDINGS, UpstreamProtocol.OPENAI_COMPAT, true),
                entry(svcBedrock, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.BEDROCK_CONVERSE, true)
        )));
        when(serviceMapper.selectCallableServiceIds(tenantId)).thenReturn(List.of(101L, 102L, 103L, 105L, 106L));

        List<VirtualRouteModelOption> options = adapter.availablePlaygroundAutoOptions(tenantId);

        assertEquals(5, options.size());
        VirtualRouteModelOption defaultAuto = options.getFirst();
        assertEquals("auto", defaultAuto.alias());
        assertEquals("COST_FIRST", defaultAuto.strategy());
        assertEquals(200000L, defaultAuto.maxContextWindow());

        var caps = defaultAuto.aggregatedCapabilities();
        assertTrue(caps.system());
        assertNotNull(caps.temperature());
        assertEquals(0.0D, caps.temperature().min());
        assertEquals(2.0D, caps.temperature().max());
        assertNotNull(caps.topP());
        assertEquals(0.1D, caps.topP().min());
        assertEquals(0.9D, caps.topP().max());
        assertEquals(8192L, caps.maxTokens());
    }

    @Test
    void returnsEmptyWhenFreeTenantDisabledPolicyOrGlobalSwitchOff() {
        Long tenantId = 201L;
        // 1. FREE 方案返回空
        when(tenantAccess.requireActiveTenant(tenantId)).thenReturn(snapshot(tenantId, TenantPlanTier.FREE));
        assertTrue(adapter.availablePlaygroundAutoOptions(tenantId).isEmpty());

        // 2. 策略关闭返回空
        when(tenantAccess.requireActiveTenant(tenantId)).thenReturn(snapshot(tenantId, TenantPlanTier.STANDARD));
        when(policyResolver.resolvePolicy(tenantId)).thenReturn(RoutePolicyConfig.defaultConfig(false));
        assertTrue(adapter.availablePlaygroundAutoOptions(tenantId).isEmpty());

        // 3. 全局开关关闭返回空
        properties.setEnabled(false);
        assertTrue(adapter.availablePlaygroundAutoOptions(tenantId).isEmpty());
    }

    @Test
    void normalizesSupportedAliasesAndResolvesDisplayNames() {
        assertTrue(adapter.isSupportedRouteAlias(" AUTO:SPEED "));
        assertEquals("auto:speed", adapter.normalizeRouteAlias(" AUTO:SPEED "));
        assertEquals("智能路由 · 极速优先", adapter.displayNameForAlias("auto:speed"));
        assertEquals("智能路由 · 默认策略", adapter.displayNameForAlias("auto"));
        assertTrue(adapter.isSupportedRouteAlias(" AUTO:Coding-Pro "));
        assertEquals("auto:coding-pro", adapter.normalizeRouteAlias(" AUTO:Coding-Pro "));
        assertEquals("智能路由 · auto:coding-pro", adapter.displayNameForAlias("auto:coding-pro"));

        assertFalse(adapter.isSupportedRouteAlias("auto:default"));
        assertNull(adapter.normalizeRouteAlias("auto:default"));
        assertFalse(adapter.isSupportedRouteAlias("auto:bad space"));
        assertNull(adapter.normalizeRouteAlias("auto:bad space"));
        assertEquals("智能路由", adapter.displayNameForAlias("auto:default"));
    }

    @Test
    void exposesCustomRouteGroupsIgnoringParticipateInAutoAndRespectsThreeLevelSwitches() {
        Long tenantId = 205L;
        when(tenantAccess.requireActiveTenant(tenantId)).thenReturn(snapshot(tenantId, TenantPlanTier.STANDARD));

        LlmServiceDO svcFlagship = service(301L, "claude-opus", 200000L,
                "{\"playground\":{\"system\":true,\"temperature\":{\"min\":0.0,\"max\":1.0},\"maxTokens\":8192}}");
        when(cacheReader.loadCandidatePool(tenantId)).thenReturn(new RouteCandidateCacheReader.CachedCandidatePool(List.of(
                entry(svcFlagship, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.ANTHROPIC_MESSAGES, false)
        )));
        when(serviceMapper.selectCallableServiceIds(tenantId)).thenReturn(List.of(301L));

        RoutePolicyConfig defaultOff = new RoutePolicyConfig(
                1L, "auto", "默认路由组", null,
                true, false, RouteStrategy.BALANCED, null, null,
                true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, false, 1L, true);
        RoutePolicyConfig codingGroup = new RoutePolicyConfig(
                2L, "auto:coding", "研发代码旗舰池", "仅限旗舰模型",
                true, true, RouteStrategy.QUALITY_FIRST, null, null,
                true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, false, 1L, true);
        RoutePolicyResolver.TenantPoliciesSnapshot snap = new RoutePolicyResolver.TenantPoliciesSnapshot(
                defaultOff, java.util.Map.of("auto:coding", new RoutePolicyResolver.ResolvedCustomGroup(codingGroup, java.util.Set.of(301L))));
        when(policyResolver.loadTenantPolicies(tenantId)).thenReturn(snap);

        // 默认 auto 组关闭不影响已启用自定义组，且旗舰模型 participateInAuto=false 仍可进入 auto:coding
        List<VirtualRouteModelOption> options = adapter.availablePlaygroundAutoOptions(tenantId);
        assertEquals(1, options.size());
        assertEquals("auto:coding", options.getFirst().alias());
        assertEquals("智能路由 · 研发代码旗舰池", options.getFirst().name());
        assertEquals("QUALITY_FIRST", options.getFirst().strategy());
        assertEquals(200000L, options.getFirst().maxContextWindow());
        assertEquals("智能路由 · 研发代码旗舰池", adapter.displayNameForAlias(tenantId, "auto:coding"));
        assertEquals("智能路由 · auto:deleted-group", adapter.displayNameForAlias(tenantId, "auto:deleted-group"));

        // 租户级智能路由总开关关闭时，默认组与自定义组一律隐藏
        RoutePolicyConfig masterOff = new RoutePolicyConfig(
                1L, "auto", "默认路由组", null,
                false, true, RouteStrategy.BALANCED, null, null,
                true, 1800, 3, UnpricedModelPolicy.MEDIAN_FALLBACK, false, 1L, true);
        when(policyResolver.loadTenantPolicies(tenantId)).thenReturn(new RoutePolicyResolver.TenantPoliciesSnapshot(
                masterOff, java.util.Map.of("auto:coding", new RoutePolicyResolver.ResolvedCustomGroup(codingGroup, java.util.Set.of(301L)))));
        assertTrue(adapter.availablePlaygroundAutoOptions(tenantId).isEmpty());
    }

    private static TenantSnapshot snapshot(Long tenantId, TenantPlanTier tier) {
        return new TenantSnapshot(tenantId, "T", "TEAM", tier, 0L, 1L, 1, null, null, 1, 1, 1);
    }

    private static LlmServiceDO service(Long id, String name, Long contextWindow, String settings) {
        LlmServiceDO svc = new LlmServiceDO();
        svc.setServiceId(id);
        svc.setName(name);
        svc.setProvider("openai");
        svc.setModelName(name);
        svc.setContextWindow(contextWindow);
        svc.setProviderSettings(settings);
        svc.setStatus(1);
        svc.setDelFlag(0);
        return svc;
    }

    private static RouteCandidateCacheReader.CachedCandidateEntry entry(
            LlmServiceDO svc, ModelOperation op, UpstreamProtocol protocol, boolean participate) {
        return new RouteCandidateCacheReader.CachedCandidateEntry(
                svc,
                List.of(new RouteCandidateCacheReader.OperationBinding(op.name(), protocol.name())),
                List.of(), participate, null, null, null, null, 0);
    }
}
