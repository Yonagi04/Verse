package com.yonagi.verse.modules.tenant.api;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TenantPlanPolicyTest {

    @Test
    void personalTenantAlwaysResolvesToFreeWithSingleMemberCap() {
        TenantPlanEntitlement fromPremium = TenantPlanPolicy.resolve("PERSONAL", TenantPlanTier.PREMIUM);
        TenantPlanEntitlement fromStandard = TenantPlanPolicy.resolve("PERSONAL", "STANDARD");

        assertEquals(TenantPlanTier.FREE, fromPremium.planTier());
        assertEquals(1, fromPremium.maxMembers());
        assertEquals(0, fromPremium.maxAdmins());
        assertEquals(0, fromPremium.maxInviteCodesPerDay());
        assertEquals(0, fromPremium.maxNotificationsPerDay());
        assertFalse(fromPremium.multimodalEnabled());
        assertFalse(fromPremium.smartRoutingEnabled());
        assertFalse(fromPremium.tenantCostLimitEnabled());
        assertEquals(fromPremium, fromStandard);
    }

    @Test
    void teamTiersDifferentiateQuotasFeaturesAndChannels() {
        TenantPlanEntitlement free = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.FREE);
        TenantPlanEntitlement standard = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.STANDARD);
        TenantPlanEntitlement premium = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.PREMIUM);

        // 成员与治理
        assertEquals(3, free.maxMembers());
        assertEquals(25, standard.maxMembers());
        assertEquals(200, premium.maxMembers());
        assertEquals(0, free.maxAdmins());
        assertEquals(5, standard.maxAdmins());
        assertNull(premium.maxAdmins());
        assertFalse(free.joinApprovalEnabled());
        assertTrue(standard.joinApprovalEnabled());
        assertFalse(free.customLogoEnabled());
        assertTrue(standard.customLogoEnabled());
        assertFalse(standard.customBannerEnabled());
        assertTrue(premium.customBannerEnabled());

        // 网关与多模态载荷
        assertEquals(5, free.maxLlmServices());
        assertEquals(30, standard.maxLlmServices());
        assertEquals(200, premium.maxLlmServices());
        assertFalse(free.multimodalEnabled());
        assertTrue(standard.multimodalEnabled());
        assertEquals(10 * 1024 * 1024, standard.maxMediaBytes());
        assertEquals(25 * 1024 * 1024, premium.maxMediaBytes());
        assertEquals(4 * 1024 * 1024, standard.maxImageJsonBytes());
        assertEquals(8 * 1024 * 1024, premium.maxImageJsonBytes());
        assertFalse(standard.enterpriseCloudProtocolEnabled());
        assertTrue(premium.enterpriseCloudProtocolEnabled());
        assertFalse(free.fallbackEnabled());
        assertTrue(standard.fallbackEnabled());
        assertFalse(standard.peakPricingEnabled());
        assertTrue(premium.peakPricingEnabled());
        assertFalse(free.smartRoutingEnabled());
        assertTrue(standard.smartRoutingEnabled());
        assertTrue(premium.smartRoutingEnabled());

        // 限流硬顶与 Key
        assertEquals(5, free.maxApiKeys());
        assertEquals(50, standard.maxApiKeys());
        assertEquals(500, premium.maxApiKeys());
        assertEquals(60, free.maxRpm());
        assertEquals(600, standard.maxRpm());
        assertEquals(6_000, premium.maxRpm());
        assertEquals(60, TenantPlanEntitlement.effectiveRateLimit(null, free.maxRpm()));
        assertEquals(60, TenantPlanEntitlement.effectiveRateLimit(2000, free.maxRpm()));
        assertEquals(30, TenantPlanEntitlement.effectiveRateLimit(30, free.maxRpm()));

        // FinOps 成本、预警与对账
        assertFalse(free.tenantCostLimitEnabled());
        assertEquals(Set.of("MONTH"), standard.allowedTenantCostPeriods());
        assertEquals(Set.of("DAY", "WEEK", "MONTH"), premium.allowedTenantCostPeriods());
        assertEquals(Set.of("IN_APP"), free.allowedAlertChannels());
        assertEquals(Set.of("IN_APP", "EMAIL"), standard.allowedAlertChannels());
        assertEquals(Set.of("IN_APP", "EMAIL", "SMS"), premium.allowedAlertChannels());
        assertFalse(free.reconciliationEnabled());
        assertTrue(standard.reconciliationEnabled());
        assertFalse(standard.reconciliationSmsEnabled());
        assertTrue(premium.reconciliationSmsEnabled());

        // 用量、审计与 PlayGround
        assertEquals(7, free.usageMaxRangeDays());
        assertEquals(90, standard.usageMaxRangeDays());
        assertEquals(366, premium.usageMaxRangeDays());
        assertFalse(free.usageSummaryExportEnabled());
        assertTrue(standard.usageSummaryExportEnabled());
        assertFalse(standard.usageRawExportEnabled());
        assertTrue(premium.usageRawExportEnabled());
        assertFalse(free.auditEnabled());
        assertEquals(0, free.auditRetentionDays());
        assertEquals(30, standard.auditRetentionDays());
        assertEquals(180, premium.auditRetentionDays());
        assertEquals(1, free.playgroundMaxLanes());
        assertEquals(2, standard.playgroundMaxLanes());
        assertEquals(3, premium.playgroundMaxLanes());
        assertEquals(3, free.playgroundMaxPresetsPerMember());
        assertEquals(30, standard.playgroundMaxPresetsPerMember());
        assertEquals(200, premium.playgroundMaxPresetsPerMember());
    }

    @Test
    void llmPlanPolicyEnforcesMultimodalAndEnterpriseProtocols() {
        TenantPlanEntitlement free = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.FREE);
        TenantPlanEntitlement standard = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.STANDARD);
        TenantPlanEntitlement premium = TenantPlanPolicy.resolve("TEAM", TenantPlanTier.PREMIUM);

        assertDoesNotThrow(() -> LlmPlanPolicy.requireAllowed(free, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.OPENAI_COMPAT));
        ClientException freeImage = assertThrows(ClientException.class,
                () -> LlmPlanPolicy.requireAllowed(free, ModelOperation.IMAGE_GENERATION, UpstreamProtocol.OPENAI_COMPAT));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), freeImage.getErrorCode());

        assertDoesNotThrow(() -> LlmPlanPolicy.requireAllowed(standard, ModelOperation.RERANK, UpstreamProtocol.OPENROUTER_RERANK));
        ClientException stdBedrock = assertThrows(ClientException.class,
                () -> LlmPlanPolicy.requireAllowed(standard, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.BEDROCK_CONVERSE));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), stdBedrock.getErrorCode());

        assertDoesNotThrow(() -> LlmPlanPolicy.requireAllowed(premium, ModelOperation.CHAT_COMPLETIONS, UpstreamProtocol.BEDROCK_CONVERSE));
        assertDoesNotThrow(() -> LlmPlanPolicy.requireAllowed(premium, ModelOperation.SPEECH, UpstreamProtocol.AZURE_OPENAI_V1));
    }
}
