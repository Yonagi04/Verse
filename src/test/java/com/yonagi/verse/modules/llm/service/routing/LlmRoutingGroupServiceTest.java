package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort.UserProfileView;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRouteGroupModelDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRouteGroupModelMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupCreateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupItemRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricePeriodType;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmRoutingGroupServiceTest {

    private TenantAccessPort tenantAccess;
    private UserDirectoryPort userDirectory;
    private TenantActivityPort activityRecorder;
    private LlmRoutingProperties routingProperties;
    private LlmRoutePolicyMapper policyMapper;
    private LlmRouteGroupModelMapper groupModelMapper;
    private LlmServiceMapper serviceMapper;
    private LlmServiceCapabilityMapper capabilityMapper;
    private LlmServiceRouteProfileMapper profileMapper;
    private LlmMetadataService metadataService;
    private PricingResolver pricingResolver;
    private SmartModelRouter smartModelRouter;
    private LlmRoutingGroupService service;

    @BeforeAll
    static void initMybatisLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, LlmRoutePolicyDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmRouteGroupModelDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmServiceDO.class);
        TableInfoHelper.initTableInfo(assistant, LlmServiceCapabilityDO.class);
    }

    @BeforeEach
    void setUp() {
        tenantAccess = mock(TenantAccessPort.class);
        userDirectory = mock(UserDirectoryPort.class);
        activityRecorder = mock(TenantActivityPort.class);
        routingProperties = new LlmRoutingProperties();
        policyMapper = mock(LlmRoutePolicyMapper.class);
        groupModelMapper = mock(LlmRouteGroupModelMapper.class);
        serviceMapper = mock(LlmServiceMapper.class);
        capabilityMapper = mock(LlmServiceCapabilityMapper.class);
        profileMapper = mock(LlmServiceRouteProfileMapper.class);
        metadataService = mock(LlmMetadataService.class);
        pricingResolver = mock(PricingResolver.class);
        smartModelRouter = mock(SmartModelRouter.class);
        when(capabilityMapper.selectList(any())).thenReturn(List.of());
        when(pricingResolver.resolveBatch(any(), anyCollection(), any())).thenReturn(Map.of());
        when(smartModelRouter.toPolicyConfig(any())).thenAnswer(inv -> {
            LlmRoutePolicyDO row = inv.getArgument(0);
            if (row == null) {
                return com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig.defaultConfig(true);
            }
            com.yonagi.verse.modules.llm.domain.routing.RouteStrategy st =
                    com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.parseOrNull(row.getDefaultStrategy());
            com.yonagi.verse.modules.llm.domain.routing.ComplexityTier floor = row.getMinQualityTier() == null
                    ? null : com.yonagi.verse.modules.llm.domain.routing.ComplexityTier.valueOf(row.getMinQualityTier());
            return new com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig(
                    row.getPolicyId(),
                    row.getRouteAlias() == null ? "auto" : row.getRouteAlias(),
                    row.getDisplayName(),
                    row.getDescription(),
                    Integer.valueOf(1).equals(row.getEnabled()),
                    !Integer.valueOf(0).equals(row.getDefaultGroupEnabled()),
                    st == null ? com.yonagi.verse.modules.llm.domain.routing.RouteStrategy.BALANCED : st,
                    floor,
                    null,
                    Integer.valueOf(1).equals(row.getSessionStickinessEnabled()),
                    row.getStickinessTtlSeconds() == null ? 1800 : row.getStickinessTtlSeconds(),
                    row.getMaxFailoverAttempts() == null ? 3 : row.getMaxFailoverAttempts(),
                    com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy.MEDIAN_FALLBACK,
                    false,
                    row.getVersion() == null ? 0L : row.getVersion(),
                    true);
        });
        ModelCapabilityProfileResolver profileResolver = new ModelCapabilityProfileResolver(new ModelCatalogRegistry());
        RoutingModelEligibilityHelper eligibilityHelper =
                new RoutingModelEligibilityHelper(capabilityMapper, pricingResolver);
        service = new LlmRoutingGroupService(
                tenantAccess, userDirectory, activityRecorder, routingProperties,
                policyMapper, groupModelMapper, serviceMapper, profileMapper,
                metadataService, eligibilityHelper, profileResolver, smartModelRouter);
    }

    @Test
    void listGroupsReportsQuotaAndMemberStatusesIncludingDisabledAndDeleted() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(standard);

        LlmRoutePolicyDO defaultRow = new LlmRoutePolicyDO();
        defaultRow.setPolicyId(1L);
        defaultRow.setTenantId(10L);
        defaultRow.setRouteAlias("auto");
        defaultRow.setEnabled(1);

        LlmRoutePolicyDO customRow = new LlmRoutePolicyDO();
        customRow.setPolicyId(2L);
        customRow.setTenantId(10L);
        customRow.setRouteAlias("auto:coding");
        customRow.setDisplayName("代码旗舰池");
        customRow.setEnabled(1);
        customRow.setDefaultStrategy("QUALITY_FIRST");
        customRow.setMinQualityTier("L3_COMPLEX");
        customRow.setSessionStickinessEnabled(1);
        customRow.setStickinessTtlSeconds(1800);
        customRow.setMaxFailoverAttempts(3);
        customRow.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        customRow.setVersion(1L);
        customRow.setUpdateTime(LocalDateTime.of(2027, 1, 1, 20, 30, 15));
        when(policyMapper.selectList(any())).thenReturn(List.of(defaultRow, customRow));

        LlmRouteGroupModelDO m1 = member(2L, 10L, 101L, 0);
        LlmRouteGroupModelDO m2 = member(2L, 10L, 102L, 1);
        LlmRouteGroupModelDO m3 = member(2L, 10L, 103L, 2);
        when(groupModelMapper.selectList(any())).thenReturn(List.of(m1, m2, m3));

        LlmServiceDO activeSvc = svc(101L, "claude-sonnet-4", 1, 0);
        LlmServiceDO disabledSvc = svc(102L, "gpt-4o", 0, 0);
        LlmServiceDO deletedSvc = svc(103L, "old-model", 1, 1);
        when(serviceMapper.selectList(any())).thenReturn(List.of(activeSvc, disabledSvc, deletedSvc));
        when(profileMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tagsByServiceIds(anyCollection())).thenReturn(Map.of());

        LlmRouteGroupListRespDTO list = service.listGroups(1L, 10L);
        assertTrue(list.isEntitled());
        assertTrue(list.isRoutingMasterEnabled());
        assertEquals(5, list.getMaxCount());
        assertEquals(1, list.getUsedCount());
        assertEquals(1, list.getGroups().size());
        LlmRouteGroupItemRespDTO item = list.getGroups().getFirst();
        assertEquals("auto:coding", item.getRouteAlias());
        assertEquals("coding", item.getSlug());
        assertEquals("2027-01-01T20:30:15", item.getUpdatedAt());
        assertEquals(1, item.getActiveModelCount());
        assertEquals(2, item.getInvalidModelCount());
        assertEquals("ACTIVE", item.getMembers().get(0).getMemberStatus());
        assertEquals("DISABLED", item.getMembers().get(1).getMemberStatus());
        assertEquals("DELETED", item.getMembers().get(2).getMemberStatus());
    }

    @Test
    void createGroupEnforcesPlanQuotaReservedSlugsDuplicateAliasAndActiveModels() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForUpdate(10L)).thenReturn(standard);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(
                Optional.of(new UserProfileView(1L, "admin", "Admin", null, 1, 0, 10L)));

        // 1. 保留词 slug（balanced / default）-> A000719
        ClientException reservedEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, validCreateReq("balanced")));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), reservedEx.getErrorCode());

        // 2. 达到 Standard 套餐上限（5 个）-> A001816
        when(policyMapper.countCustomGroupsByTenant(10L)).thenReturn(5L);
        ClientException quotaEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, validCreateReq("coding")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_ROUTE_GROUP_LIMIT_EXCEEDED.code(), quotaEx.getErrorCode());

        // 3. 空模型列表 -> A000722；所选模型非当前启用模型 -> A000701
        when(policyMapper.countCustomGroupsByTenant(10L)).thenReturn(1L);
        LlmRouteGroupCreateReqDTO emptyReq = validCreateReq("coding");
        emptyReq.setServiceIds(List.of());
        ClientException emptyModelsEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, emptyReq));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_MODELS_EMPTY.code(), emptyModelsEx.getErrorCode());

        when(serviceMapper.selectCount(any())).thenReturn(0L);
        ClientException missingModelEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, validCreateReq("coding")));
        assertEquals(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(), missingModelEx.getErrorCode());

        // 4. 别名冲突（DuplicateKeyException）-> A000720
        LlmServiceDO activeSvc = svc(101L, "claude-sonnet-4", 1, 0);
        when(serviceMapper.selectCount(any())).thenReturn(1L);
        when(serviceMapper.selectList(any())).thenReturn(List.of(activeSvc));
        when(policyMapper.insert(any(LlmRoutePolicyDO.class))).thenThrow(new DuplicateKeyException("dup"));
        ClientException dupEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, validCreateReq("coding")));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_ALIAS_DUPLICATED.code(), dupEx.getErrorCode());

        // 5. 正常创建成功并通过单次 insertBatch 写入成员（显式 createTime）与审计动态
        when(policyMapper.insert(any(LlmRoutePolicyDO.class))).thenReturn(1);
        when(groupModelMapper.insertBatch(anyList())).thenReturn(1);
        when(groupModelMapper.selectList(any())).thenReturn(List.of(member(1L, 10L, 101L, 0)));
        when(profileMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tagsByServiceIds(anyCollection())).thenReturn(Map.of());
        LlmRouteGroupItemRespDTO created = service.createGroup(1L, 10L, validCreateReq("coding"));
        assertEquals("auto:coding", created.getRouteAlias());
        assertEquals("L3_COMPLEX", created.getMinQualityTier());
        assertNotNull(created.getUpdatedAt());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<LlmRouteGroupModelDO>> batchCap = ArgumentCaptor.forClass(List.class);
        verify(groupModelMapper).insertBatch(batchCap.capture());
        verify(groupModelMapper, never()).insert(any(LlmRouteGroupModelDO.class));
        assertEquals(1, batchCap.getValue().size());
        assertEquals(101L, batchCap.getValue().getFirst().getServiceId());
        assertNotNull(batchCap.getValue().getFirst().getCreateTime());
        verify(activityRecorder).record(eq(10L), any());
    }

    @Test
    void updateGroupEnforcesOptimisticLockAndDeleteHandlesMissingOrProtectedGroup() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(standard);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(
                Optional.of(new UserProfileView(1L, "admin", "Admin", null, 1, 0, 10L)));

        LlmRoutePolicyDO existing = new LlmRoutePolicyDO();
        existing.setPolicyId(20L);
        existing.setTenantId(10L);
        existing.setRouteAlias("auto:coding");
        existing.setDisplayName("代码池");
        existing.setEnabled(1);
        existing.setDefaultStrategy("BALANCED");
        existing.setSessionStickinessEnabled(1);
        existing.setStickinessTtlSeconds(1800);
        existing.setMaxFailoverAttempts(3);
        existing.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        existing.setVersion(2L);
        when(policyMapper.selectOne(any())).thenReturn(existing);
        when(serviceMapper.selectCount(any())).thenReturn(1L);
        when(serviceMapper.selectList(any())).thenReturn(List.of(svc(101L, "claude-sonnet-4", 1, 0)));
        when(groupModelMapper.selectList(any())).thenReturn(List.of(member(20L, 10L, 101L, 0)));
        when(policyMapper.update(any(), any())).thenReturn(0);

        LlmRouteGroupUpdateReqDTO updateReq = new LlmRouteGroupUpdateReqDTO();
        updateReq.setDisplayName("代码池 v2");
        updateReq.setEnabled(true);
        updateReq.setServiceIds(List.of(101L));
        updateReq.setDefaultStrategy("QUALITY_FIRST");
        updateReq.setSessionStickinessEnabled(true);
        updateReq.setStickinessTtlSeconds(1800);
        updateReq.setMaxFailoverAttempts(3);
        updateReq.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        updateReq.setExpectedVersion(1L);

        ClientException conflictEx = assertThrows(ClientException.class, () -> service.updateGroup(1L, 10L, 20L, updateReq));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT.code(), conflictEx.getErrorCode());

        // 不存在或为内置 auto 组（被查询过滤）-> A000721
        when(policyMapper.selectOne(any())).thenReturn(null);
        ClientException notExistEx = assertThrows(ClientException.class, () -> service.deleteGroup(1L, 10L, 1L));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST.code(), notExistEx.getErrorCode());

        // 正常删除自定义组：必须严格先删主表再删子表（与 updateGroup 保持同一父 -> 子锁序）
        when(policyMapper.selectOne(any())).thenReturn(existing);
        when(policyMapper.delete(any())).thenReturn(1);
        assertTrue(service.deleteGroup(1L, 10L, 20L));
        InOrder order = inOrder(policyMapper, groupModelMapper);
        order.verify(policyMapper).delete(any());
        order.verify(groupModelMapper).delete(any());
        verify(activityRecorder).record(eq(10L), any());
    }

    @Test
    void deleteGroupThrowsNotExistAndSkipsChildDeleteAndAuditOnConcurrentDoubleDelete() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(standard);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(
                Optional.of(new UserProfileView(1L, "admin", "Admin", null, 1, 0, 10L)));

        LlmRoutePolicyDO existing = new LlmRoutePolicyDO();
        existing.setId(99L);
        existing.setPolicyId(20L);
        existing.setTenantId(10L);
        existing.setRouteAlias("auto:coding");
        existing.setDisplayName("代码池");
        when(policyMapper.selectOne(any())).thenReturn(existing);
        // 模拟并发双删：后进入线程主表删除影响行数为 0
        when(policyMapper.delete(any())).thenReturn(0);

        ClientException ex = assertThrows(ClientException.class, () -> service.deleteGroup(1L, 10L, 20L));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST.code(), ex.getErrorCode());
        verify(groupModelMapper, never()).delete(any());
        verify(activityRecorder, never()).record(any(), any());
    }

    @Test
    void updateGroupWithDisabledEmptyModelsSkipsInsertBatch() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.lockActiveTenantForShare(10L)).thenReturn(standard);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(
                Optional.of(new UserProfileView(1L, "admin", "Admin", null, 1, 0, 10L)));

        LlmRoutePolicyDO existing = new LlmRoutePolicyDO();
        existing.setId(55L);
        existing.setPolicyId(20L);
        existing.setTenantId(10L);
        existing.setRouteAlias("auto:coding");
        existing.setDisplayName("代码池");
        existing.setEnabled(1);
        existing.setDefaultStrategy("BALANCED");
        existing.setSessionStickinessEnabled(1);
        existing.setStickinessTtlSeconds(1800);
        existing.setMaxFailoverAttempts(3);
        existing.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        existing.setVersion(2L);
        when(policyMapper.selectOne(any())).thenReturn(existing);
        when(policyMapper.update(any(), any())).thenReturn(1);
        when(groupModelMapper.selectList(any())).thenReturn(List.of());

        LlmRouteGroupUpdateReqDTO req = new LlmRouteGroupUpdateReqDTO();
        req.setDisplayName("代码池");
        req.setEnabled(false);
        req.setServiceIds(List.of());
        req.setDefaultStrategy("BALANCED");
        req.setSessionStickinessEnabled(true);
        req.setStickinessTtlSeconds(1800);
        req.setMaxFailoverAttempts(3);
        req.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        req.setExpectedVersion(2L);

        LlmRouteGroupItemRespDTO updated = service.updateGroup(1L, 10L, 20L, req);
        assertFalse(updated.isEnabled());
        verify(groupModelMapper).delete(any());
        verify(groupModelMapper, never()).insertBatch(anyList());
    }

    @Test
    void createGroupRejectsNonChatServicesAndListGroupsAlignsPriceTierAndUnsupportedStatus() {
        TenantSnapshot standard = tenant(10L, TenantPlanTier.STANDARD);
        when(tenantAccess.requireMember(1L, 10L)).thenReturn(standard);
        when(tenantAccess.lockActiveTenantForUpdate(10L)).thenReturn(standard);
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(
                Optional.of(new UserProfileView(1L, "admin", "Admin", null, 1, 0, 10L)));
        when(policyMapper.countCustomGroupsByTenant(10L)).thenReturn(0L);

        // 1. 建组包含仅绑定 EMBEDDINGS 的非对话模型 -> 拒绝（LLM_ROUTING_PARAM_INVALID）
        when(serviceMapper.selectCount(any())).thenReturn(1L);
        when(capabilityMapper.selectList(any())).thenReturn(List.of(cap(201L, ModelOperation.EMBEDDINGS.name(), 1)));
        LlmRouteGroupCreateReqDTO embedReq = validCreateReq("embed-only");
        embedReq.setServiceIds(List.of(201L));
        ClientException nonChatEx = assertThrows(ClientException.class, () -> service.createGroup(1L, 10L, embedReq));
        assertEquals(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID.code(), nonChatEx.getErrorCode());

        // 2. 列表展示：私有高价模型按租户活跃对话模型价格分位升档至 Tier 3（与策略页一致），非对话成员标为 UNSUPPORTED
        LlmRoutePolicyDO customRow = new LlmRoutePolicyDO();
        customRow.setPolicyId(30L);
        customRow.setTenantId(10L);
        customRow.setRouteAlias("auto:private");
        customRow.setDisplayName("私有模型池");
        customRow.setEnabled(1);
        customRow.setDefaultStrategy("BALANCED");
        customRow.setSessionStickinessEnabled(1);
        customRow.setStickinessTtlSeconds(1800);
        customRow.setMaxFailoverAttempts(3);
        customRow.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        customRow.setVersion(1L);
        when(policyMapper.selectList(any())).thenReturn(List.of(customRow));
        when(groupModelMapper.selectList(any())).thenReturn(List.of(
                member(30L, 10L, 302L, 0),
                member(30L, 10L, 201L, 1)));

        LlmServiceDO embedSvc = svc(201L, "embed-v1", 1, 0);
        LlmServiceDO lowPrivate = svc(301L, "corp-base", 1, 0);
        LlmServiceDO highPrivate = svc(302L, "corp-alpha", 1, 0);
        lowPrivate.setProvider("custom");
        lowPrivate.setModelName("corp-base-v1");
        highPrivate.setProvider("custom");
        highPrivate.setModelName("corp-alpha-v1");
        when(serviceMapper.selectList(any())).thenReturn(List.of(embedSvc, lowPrivate, highPrivate));
        when(capabilityMapper.selectList(any())).thenReturn(List.of(
                cap(201L, ModelOperation.EMBEDDINGS.name(), 1),
                cap(301L, ModelOperation.CHAT_COMPLETIONS.name(), 1),
                cap(302L, ModelOperation.RESPONSES.name(), 1)));
        when(profileMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tagsByServiceIds(anyCollection())).thenReturn(Map.of());
        when(pricingResolver.resolveBatch(eq(10L), anyCollection(), any())).thenReturn(Map.of(
                301L, tokenPricing(1L, "10", "20"),
                302L, tokenPricing(2L, "100", "200")));

        LlmRouteGroupListRespDTO resp = service.listGroups(1L, 10L);
        LlmRouteGroupItemRespDTO item = resp.getGroups().getFirst();
        assertEquals(1, item.getActiveModelCount());
        assertEquals(1, item.getInvalidModelCount());
        // 302 价格分位为 1.0（>= 0.75），未命中内置目录时由 Tier 2 升至 Tier 3，与策略页口径一致
        assertEquals("ACTIVE", item.getMembers().get(0).getMemberStatus());
        assertEquals(3, item.getMembers().get(0).getEffectiveTier());
        // 201 仅支持 EMBEDDINGS -> 标为 UNSUPPORTED 且 effectiveTier 为空
        assertEquals("UNSUPPORTED", item.getMembers().get(1).getMemberStatus());
        assertNull(item.getMembers().get(1).getEffectiveTier());
    }

    @Test
    void freeTenantSeesUnentitledWithZeroMaxQuota() {
        TenantSnapshot free = tenant(11L, TenantPlanTier.FREE);
        when(tenantAccess.requireMember(1L, 11L)).thenReturn(free);
        when(policyMapper.selectList(any())).thenReturn(List.of());

        LlmRouteGroupListRespDTO resp = service.listGroups(1L, 11L);
        assertFalse(resp.isEntitled());
        assertEquals(0, resp.getMaxCount());
        assertEquals(0, resp.getUsedCount());
    }

    private static TenantSnapshot tenant(Long id, TenantPlanTier tier) {
        return new TenantSnapshot(id, "T", "TEAM", tier, 1L, 1L, 1, 600, 100_000, 1, 1, 1);
    }

    private static LlmServiceDO svc(Long id, String name, int status, int delFlag) {
        LlmServiceDO s = new LlmServiceDO();
        s.setServiceId(id);
        s.setTenantId(10L);
        s.setName(name);
        s.setProvider("anthropic");
        s.setModelName(name);
        s.setStatus(status);
        s.setDelFlag(delFlag);
        return s;
    }

    private static LlmRouteGroupModelDO member(Long policyId, Long tenantId, Long serviceId, int ignoredOrder) {
        LlmRouteGroupModelDO row = new LlmRouteGroupModelDO();
        row.setPolicyId(policyId);
        row.setTenantId(tenantId);
        row.setServiceId(serviceId);
        return row;
    }

    private static LlmServiceCapabilityDO cap(Long serviceId, String operation, int enabled) {
        LlmServiceCapabilityDO row = new LlmServiceCapabilityDO();
        row.setServiceId(serviceId);
        row.setOperation(operation);
        row.setEnabled(enabled);
        row.setUpstreamProtocol("OPENAI_COMPAT");
        return row;
    }

    private static PricingSnapshot tokenPricing(Long id, String inputFen, String outputFen) {
        return new PricingSnapshot(
                id, BillingMode.TOKEN, "CNY", PricePeriodType.BASE, null,
                new BigDecimal(inputFen), new BigDecimal(inputFen), new BigDecimal(outputFen), null,
                Instant.EPOCH, null);
    }

    private static LlmRouteGroupCreateReqDTO validCreateReq(String slug) {
        LlmRouteGroupCreateReqDTO req = new LlmRouteGroupCreateReqDTO();
        req.setSlug(slug);
        req.setDisplayName("代码旗舰池");
        req.setDescription("研发专用");
        req.setEnabled(true);
        req.setServiceIds(List.of(101L));
        req.setDefaultStrategy("QUALITY_FIRST");
        req.setMinQualityTier("L3_COMPLEX");
        req.setSessionStickinessEnabled(true);
        req.setStickinessTtlSeconds(1800);
        req.setMaxFailoverAttempts(3);
        req.setUnpricedModelPolicy("MEDIAN_FALLBACK");
        return req;
    }
}
