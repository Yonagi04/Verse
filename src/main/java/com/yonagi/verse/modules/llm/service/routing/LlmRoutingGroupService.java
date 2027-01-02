package com.yonagi.verse.modules.llm.service.routing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRouteGroupModelDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRouteGroupModelMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupCreateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupItemRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupListRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteGroupUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 租户自定义命名路由组（Named Route Groups）控制面管理服务。
 *
 * <p>严格维护全局锁序（创建：{@code t_tenant FOR UPDATE -> requireAdmin -> t_user FOR SHARE} 串行化套餐配额；
 * 更新/删除：{@code t_tenant FOR SHARE -> requireAdmin -> t_user FOR SHARE} + 乐观锁），
 * 并对停用或已删除的成员模型保留只读失效诊断提示而不阻塞模型管理生命周期。</p>
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingGroupService {

    private static final int MIN_TTL_SECONDS = 60;
    private static final int MAX_TTL_SECONDS = 86400;
    private static final int MIN_FAILOVER_ATTEMPTS = 1;
    private static final int MAX_FAILOVER_ATTEMPTS = 5;
    private static final int MAX_MODELS_PER_GROUP = 200;

    private static final String MEMBER_STATUS_ACTIVE = "ACTIVE";
    private static final String MEMBER_STATUS_DISABLED = "DISABLED";
    private static final String MEMBER_STATUS_DELETED = "DELETED";
    private static final String MEMBER_STATUS_UNSUPPORTED = "UNSUPPORTED";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantAccessPort tenantAccess;
    private final UserDirectoryPort userDirectory;
    private final TenantActivityPort activityRecorder;
    private final LlmRoutingProperties routingProperties;
    private final LlmRoutePolicyMapper policyMapper;
    private final LlmRouteGroupModelMapper groupModelMapper;
    private final LlmServiceMapper serviceMapper;
    private final LlmServiceRouteProfileMapper profileMapper;
    private final LlmMetadataService metadataService;
    private final RoutingModelEligibilityHelper eligibilityHelper;
    private final ModelCapabilityProfileResolver profileResolver;
    private final RoutePolicyResolver policyResolver;

    /**
     * 查询当前租户全部自定义命名路由组列表及套餐配额概览（全成员可读；实时诊断失效模型状态）。
     */
    public LlmRouteGroupListRespDTO listGroups(Long userId, Long tenantId) {
        TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        boolean entitled = tenant.entitlement().smartRoutingEnabled();
        int maxCount = Math.max(0, tenant.entitlement().maxCustomRouteGroups());

        List<LlmRoutePolicyDO> allRows = policyMapper.selectList(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getTenantId, tenantId));
        LlmRoutePolicyDO defaultRow = null;
        List<LlmRoutePolicyDO> customRows = new ArrayList<>();
        if (allRows != null) {
            for (LlmRoutePolicyDO row : allRows) {
                if (RouteAliasResolver.AUTO_ALIAS.equalsIgnoreCase(row.getRouteAlias())) {
                    defaultRow = row;
                } else {
                    customRows.add(row);
                }
            }
        }
        customRows.sort(Comparator.comparing(LlmRoutePolicyDO::getRouteAlias, Comparator.nullsLast(String::compareTo)));

        RoutePolicyConfig defaultConfig = policyResolver.toPolicyConfig(defaultRow);
        List<LlmRouteGroupItemRespDTO> groupViews = assembleGroupViews(tenantId, customRows);

        LlmRouteGroupListRespDTO resp = new LlmRouteGroupListRespDTO();
        resp.setEntitled(entitled);
        resp.setGlobalEnabled(routingProperties.isEnabled());
        resp.setRoutingMasterEnabled(entitled && defaultConfig.enabled());
        resp.setUsedCount(groupViews.size());
        resp.setMaxCount(maxCount);
        resp.setGroups(groupViews);
        return resp;
    }

    /**
     * 创建自定义命名路由组（管理员 + 付费套餐 + 租户排他锁配额校验 + 唯一别名防重）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public LlmRouteGroupItemRespDTO createGroup(Long userId, Long tenantId, LlmRouteGroupCreateReqDTO req) {
        if (req == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        String normalizedAlias = RouteAliasResolver.normalizeCustomAliasOrNull(req.getSlug());
        if (normalizedAlias == null) {
            throw new ClientException(
                    "自定义路由组标识非法：仅支持 2~32 位小写字母、数字、-/_，须以字母或数字开头且不可使用 balanced/cost/quality/speed/default/system 保留词",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        String displayName = normalizeDisplayName(req.getDisplayName());
        String description = normalizeDescription(req.getDescription());
        RouteStrategy strategy = validateStrategy(req.getDefaultStrategy());
        ComplexityTier minQualityTier = validateOptionalMinQualityTier(req.getMinQualityTier());
        UnpricedModelPolicy unpricedPolicy = validateUnpricedPolicy(req.getUnpricedModelPolicy());
        RouteWeights customWeights = validateCustomWeights(
                req.getWeightCapability(), req.getWeightCost(),
                req.getWeightLatency(), req.getWeightAvailability());
        validateCommonBounds(req.getEnabled(), req.getSessionStickinessEnabled(),
                req.getStickinessTtlSeconds(), req.getMaxFailoverAttempts());
        List<Long> serviceIds = normalizeServiceIds(req.getServiceIds(), true);

        // 全局锁序：先锁租户行串行化配额计数，再验管理员与操作人活跃态。
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForUpdate(tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        requireSmartRoutingEntitled(tenant);

        int maxGroups = Math.max(0, tenant.entitlement().maxCustomRouteGroups());
        long currentCount = policyMapper.countCustomGroupsByTenant(tenantId);
        if (currentCount >= maxGroups) {
            throw new ClientException(
                    "当前方案最多支持创建 " + maxGroups + " 个自定义路由组，请精简或升级方案",
                    TenantPlanErrorCodeEnum.PLAN_ROUTE_GROUP_LIMIT_EXCEEDED);
        }
        requireAllActiveOwnedServices(tenantId, serviceIds);

        LocalDateTime now = LocalDateTime.now(SHANGHAI).truncatedTo(ChronoUnit.MILLIS);
        LlmRoutePolicyDO row = new LlmRoutePolicyDO();
        row.setPolicyId(SnowflakeIdUtil.nextId());
        row.setTenantId(tenantId);
        row.setRouteAlias(normalizedAlias);
        row.setEnabled(Boolean.TRUE.equals(req.getEnabled()) ? 1 : 0);
        row.setDefaultGroupEnabled(1);
        row.setDisplayName(displayName);
        row.setDescription(description);
        row.setDefaultStrategy(strategy.name());
        row.setMinQualityTier(minQualityTier == null ? null : minQualityTier.name());
        row.setWeightCapability(customWeights == null ? null : customWeights.capability());
        row.setWeightCost(customWeights == null ? null : customWeights.cost());
        row.setWeightLatency(customWeights == null ? null : customWeights.latency());
        row.setWeightAvailability(customWeights == null ? null : customWeights.availability());
        row.setSessionStickinessEnabled(Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0);
        row.setStickinessTtlSeconds(req.getStickinessTtlSeconds());
        row.setMaxFailoverAttempts(req.getMaxFailoverAttempts());
        row.setUnpricedModelPolicy(unpricedPolicy.name());
        // 自定义路由组恒不支持影子模式，避免固定模型旁路对比目标歧义。
        row.setShadowModeEnabled(0);
        row.setVersion(1L);
        row.setUpdatedBy(userId);
        row.setCreateTime(now);
        row.setUpdateTime(now);
        try {
            policyMapper.insert(row);
        } catch (DuplicateKeyException e) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_ALIAS_DUPLICATED);
        }
        insertGroupMembers(tenantId, row.getPolicyId(), serviceIds, now);

        activityRecorder.record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_ROUTING_GROUP_CREATED)
                .actor(userId)
                .target(TenantActivityTargetType.TENANT, tenantId, tenant.name())
                .detail("routeAlias", normalizedAlias)
                .detail("displayName", displayName)
                .detail("modelCount", serviceIds.size()));

        return assembleGroupViews(tenantId, List.of(row)).getFirst();
    }

    /**
     * 更新自定义命名路由组配置与显式候选模型列表（管理员 + 付费套餐 + 乐观锁并发保护）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public LlmRouteGroupItemRespDTO updateGroup(Long userId, Long tenantId, Long policyId,
                                                LlmRouteGroupUpdateReqDTO req) {
        if (policyId == null || req == null || req.getExpectedVersion() == null || req.getExpectedVersion() < 0L) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        String displayName = normalizeDisplayName(req.getDisplayName());
        String description = normalizeDescription(req.getDescription());
        RouteStrategy strategy = validateStrategy(req.getDefaultStrategy());
        ComplexityTier minQualityTier = validateOptionalMinQualityTier(req.getMinQualityTier());
        UnpricedModelPolicy unpricedPolicy = validateUnpricedPolicy(req.getUnpricedModelPolicy());
        RouteWeights customWeights = validateCustomWeights(
                req.getWeightCapability(), req.getWeightCost(),
                req.getWeightLatency(), req.getWeightAvailability());
        validateCommonBounds(req.getEnabled(), req.getSessionStickinessEnabled(),
                req.getStickinessTtlSeconds(), req.getMaxFailoverAttempts());
        boolean nextEnabled = Boolean.TRUE.equals(req.getEnabled());
        List<Long> serviceIds = normalizeServiceIds(req.getServiceIds(), nextEnabled);

        TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        requireSmartRoutingEntitled(tenant);

        LlmRoutePolicyDO existing = policyMapper.selectOne(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getPolicyId, policyId)
                .ne(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS));
        if (existing == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST);
        }
        if (!serviceIds.isEmpty()) {
            requireAllActiveOwnedServices(tenantId, serviceIds);
        }

        List<Long> oldMemberIds = groupModelMapper.selectList(Wrappers.lambdaQuery(LlmRouteGroupModelDO.class)
                        .eq(LlmRouteGroupModelDO::getTenantId, tenantId)
                        .eq(LlmRouteGroupModelDO::getPolicyId, policyId))
                .stream()
                .map(LlmRouteGroupModelDO::getServiceId)
                .toList();

        long expectedVersion = req.getExpectedVersion();
        LocalDateTime now = LocalDateTime.now(SHANGHAI).truncatedTo(ChronoUnit.MILLIS);
        int updated = policyMapper.update(null, Wrappers.lambdaUpdate(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getId, existing.getId())
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getPolicyId, policyId)
                .ne(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS)
                .eq(LlmRoutePolicyDO::getVersion, expectedVersion)
                .set(LlmRoutePolicyDO::getEnabled, nextEnabled ? 1 : 0)
                .set(LlmRoutePolicyDO::getDisplayName, displayName)
                .set(LlmRoutePolicyDO::getDescription, description)
                .set(LlmRoutePolicyDO::getDefaultStrategy, strategy.name())
                .set(LlmRoutePolicyDO::getMinQualityTier, minQualityTier == null ? null : minQualityTier.name())
                .set(LlmRoutePolicyDO::getWeightCapability, customWeights == null ? null : customWeights.capability())
                .set(LlmRoutePolicyDO::getWeightCost, customWeights == null ? null : customWeights.cost())
                .set(LlmRoutePolicyDO::getWeightLatency, customWeights == null ? null : customWeights.latency())
                .set(LlmRoutePolicyDO::getWeightAvailability, customWeights == null ? null : customWeights.availability())
                .set(LlmRoutePolicyDO::getSessionStickinessEnabled, Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0)
                .set(LlmRoutePolicyDO::getStickinessTtlSeconds, req.getStickinessTtlSeconds())
                .set(LlmRoutePolicyDO::getMaxFailoverAttempts, req.getMaxFailoverAttempts())
                .set(LlmRoutePolicyDO::getUnpricedModelPolicy, unpricedPolicy.name())
                .set(LlmRoutePolicyDO::getShadowModeEnabled, 0)
                .set(LlmRoutePolicyDO::getVersion, expectedVersion + 1L)
                .set(LlmRoutePolicyDO::getUpdatedBy, userId)
                .set(LlmRoutePolicyDO::getUpdateTime, now));
        if (updated == 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT);
        }

        groupModelMapper.delete(Wrappers.lambdaQuery(LlmRouteGroupModelDO.class)
                .eq(LlmRouteGroupModelDO::getTenantId, tenantId)
                .eq(LlmRouteGroupModelDO::getPolicyId, policyId));
        insertGroupMembers(tenantId, policyId, serviceIds, now);

        List<String> changedFields = diffGroupFields(existing, displayName, description, nextEnabled,
                strategy, minQualityTier, customWeights, req, unpricedPolicy, oldMemberIds, serviceIds);
        if (!changedFields.isEmpty()) {
            activityRecorder.record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_ROUTING_GROUP_UPDATED)
                    .actor(userId)
                    .target(TenantActivityTargetType.TENANT, tenantId, tenant.name())
                    .detail("routeAlias", existing.getRouteAlias())
                    .detail("changedFields", changedFields));
        }

        existing.setEnabled(nextEnabled ? 1 : 0);
        existing.setDisplayName(displayName);
        existing.setDescription(description);
        existing.setDefaultStrategy(strategy.name());
        existing.setMinQualityTier(minQualityTier == null ? null : minQualityTier.name());
        existing.setWeightCapability(customWeights == null ? null : customWeights.capability());
        existing.setWeightCost(customWeights == null ? null : customWeights.cost());
        existing.setWeightLatency(customWeights == null ? null : customWeights.latency());
        existing.setWeightAvailability(customWeights == null ? null : customWeights.availability());
        existing.setSessionStickinessEnabled(Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0);
        existing.setStickinessTtlSeconds(req.getStickinessTtlSeconds());
        existing.setMaxFailoverAttempts(req.getMaxFailoverAttempts());
        existing.setUnpricedModelPolicy(unpricedPolicy.name());
        existing.setVersion(expectedVersion + 1L);
        existing.setUpdateTime(now);
        return assembleGroupViews(tenantId, List.of(existing)).getFirst();
    }

    /**
     * 删除自定义命名路由组及其成员关联（管理员可操作，允许降级后清理超限存量组；内置默认 auto 不可删除）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean deleteGroup(Long userId, Long tenantId, Long policyId) {
        if (policyId == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }

        LlmRoutePolicyDO existing = policyMapper.selectOne(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getPolicyId, policyId)
                .ne(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS));
        if (existing == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST);
        }
        // 与 updateGroup 保持一致的“父行 -> 子表”锁序，避免 AB-BA 死锁、并发双删漏检与 RC 下孤儿关联行。
        int deleted = policyMapper.delete(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getId, existing.getId())
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getPolicyId, policyId)
                .ne(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS));
        if (deleted == 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_NOT_EXIST);
        }
        groupModelMapper.delete(Wrappers.lambdaQuery(LlmRouteGroupModelDO.class)
                .eq(LlmRouteGroupModelDO::getTenantId, tenantId)
                .eq(LlmRouteGroupModelDO::getPolicyId, policyId));

        activityRecorder.record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_ROUTING_GROUP_DELETED)
                .actor(userId)
                .target(TenantActivityTargetType.TENANT, tenantId, tenant.name())
                .detail("routeAlias", existing.getRouteAlias())
                .detail("displayName", existing.getDisplayName() == null ? existing.getRouteAlias() : existing.getDisplayName()));
        return Boolean.TRUE;
    }

    private List<LlmRouteGroupItemRespDTO> assembleGroupViews(Long tenantId, List<LlmRoutePolicyDO> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<Long> policyIds = rows.stream().map(LlmRoutePolicyDO::getPolicyId).filter(Objects::nonNull).toList();
        Map<Long, List<Long>> memberIdsByPolicy = new HashMap<>();
        Set<Long> allServiceIds = new LinkedHashSet<>();
        if (!policyIds.isEmpty()) {
            List<LlmRouteGroupModelDO> links = groupModelMapper.selectList(
                    Wrappers.lambdaQuery(LlmRouteGroupModelDO.class)
                            .eq(LlmRouteGroupModelDO::getTenantId, tenantId)
                            .in(LlmRouteGroupModelDO::getPolicyId, policyIds)
                            .orderByAsc(LlmRouteGroupModelDO::getId));
            if (links != null) {
                for (LlmRouteGroupModelDO link : links) {
                    memberIdsByPolicy.computeIfAbsent(link.getPolicyId(), ignored -> new ArrayList<>())
                            .add(link.getServiceId());
                    allServiceIds.add(link.getServiceId());
                }
            }
        }

        // 不加 status=1 / del_flag=0 过滤，以便管理界面准确提示“已停用”、“已删除”与“不支持对话路由”的失效成员。
        Map<Long, LlmServiceDO> serviceById = new HashMap<>();
        Map<Long, List<String>> tagsByService = Map.of();
        Map<Long, LlmServiceRouteProfileDO> profilesByService = new HashMap<>();
        Set<Long> capableChatIds = Set.of();
        Map<Long, Double> pricePercentiles = Map.of();
        if (!allServiceIds.isEmpty()) {
            List<LlmServiceDO> services = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .in(LlmServiceDO::getServiceId, allServiceIds));
            Set<Long> activeMemberIds = new LinkedHashSet<>();
            if (services != null) {
                for (LlmServiceDO svc : services) {
                    serviceById.put(svc.getServiceId(), svc);
                    if (!Integer.valueOf(1).equals(svc.getDelFlag())
                            && Integer.valueOf(1).equals(svc.getStatus())
                            && svc.getServiceId() != null) {
                        activeMemberIds.add(svc.getServiceId());
                    }
                }
            }
            tagsByService = metadataService.tagsByServiceIds(allServiceIds);
            List<LlmServiceRouteProfileDO> profileRows = profileMapper.selectList(
                    Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                            .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                            .in(LlmServiceRouteProfileDO::getServiceId, allServiceIds));
            if (profileRows != null) {
                for (LlmServiceRouteProfileDO pr : profileRows) {
                    profilesByService.put(pr.getServiceId(), pr);
                }
            }
            if (!activeMemberIds.isEmpty()) {
                // 使用与策略页一致的租户全量活跃对话模型池计算价格分位，确保两页 effectiveTier 完全一致。
                List<LlmServiceDO> activeTenantServices = serviceMapper.selectList(
                        Wrappers.lambdaQuery(LlmServiceDO.class)
                                .select(LlmServiceDO::getServiceId, LlmServiceDO::getStatus, LlmServiceDO::getDelFlag)
                                .eq(LlmServiceDO::getTenantId, tenantId)
                                .eq(LlmServiceDO::getStatus, 1)
                                .eq(LlmServiceDO::getDelFlag, 0));
                List<Long> activeTenantIds = new ArrayList<>();
                if (activeTenantServices != null) {
                    for (LlmServiceDO svc : activeTenantServices) {
                        if (svc != null && svc.getServiceId() != null
                                && Integer.valueOf(1).equals(svc.getStatus())
                                && !Integer.valueOf(1).equals(svc.getDelFlag())) {
                            activeTenantIds.add(svc.getServiceId());
                        }
                    }
                }
                Set<Long> capabilityCheckIds = new LinkedHashSet<>(activeTenantIds);
                capabilityCheckIds.addAll(activeMemberIds);
                capableChatIds = eligibilityHelper.resolveTextGenerationCapableIds(capabilityCheckIds);
                List<Long> tenantChatIds = new ArrayList<>(activeTenantIds.size());
                for (Long activeId : activeTenantIds) {
                    if (capableChatIds.contains(activeId)) {
                        tenantChatIds.add(activeId);
                    }
                }
                pricePercentiles = eligibilityHelper.computeRepresentativePricePercentiles(
                        tenantId, tenantChatIds, Instant.now());
            }
        }

        List<LlmRouteGroupItemRespDTO> result = new ArrayList<>(rows.size());
        for (LlmRoutePolicyDO row : rows) {
            RoutePolicyConfig cfg = policyResolver.toPolicyConfig(row);
            RouteWeights effectiveWeights = cfg.resolveWeights(cfg.defaultStrategy(), false);
            LlmRouteGroupItemRespDTO dto = new LlmRouteGroupItemRespDTO();
            dto.setPolicyId(row.getPolicyId());
            dto.setRouteAlias(cfg.routeAlias());
            dto.setSlug(cfg.routeAlias().startsWith(RouteAliasResolver.AUTO_PREFIX)
                    ? cfg.routeAlias().substring(RouteAliasResolver.AUTO_PREFIX.length()) : cfg.routeAlias());
            dto.setDisplayName(row.getDisplayName() != null ? row.getDisplayName() : cfg.routeAlias());
            dto.setDescription(row.getDescription());
            dto.setEnabled(cfg.enabled());
            dto.setDefaultStrategy(cfg.defaultStrategy().name());
            dto.setMinQualityTier(cfg.minQualityTier() == null ? null : cfg.minQualityTier().name());
            dto.setWeightCapability(cfg.customWeights() == null ? null : cfg.customWeights().capability());
            dto.setWeightCost(cfg.customWeights() == null ? null : cfg.customWeights().cost());
            dto.setWeightLatency(cfg.customWeights() == null ? null : cfg.customWeights().latency());
            dto.setWeightAvailability(cfg.customWeights() == null ? null : cfg.customWeights().availability());
            dto.setEffectiveWeightCapability(effectiveWeights.capability());
            dto.setEffectiveWeightCost(effectiveWeights.cost());
            dto.setEffectiveWeightLatency(effectiveWeights.latency());
            dto.setEffectiveWeightAvailability(effectiveWeights.availability());
            dto.setSessionStickinessEnabled(cfg.sessionStickinessEnabled());
            dto.setStickinessTtlSeconds(cfg.stickinessTtlSeconds());
            dto.setMaxFailoverAttempts(cfg.maxFailoverAttempts());
            dto.setUnpricedModelPolicy(cfg.unpricedModelPolicy().name());
            dto.setVersion(cfg.version());
            dto.setUpdatedAt(formatPolicyTimestamp(row));

            List<Long> memberIds = memberIdsByPolicy.getOrDefault(row.getPolicyId(), List.of());
            List<LlmRouteGroupItemRespDTO.MemberModelItem> members = new ArrayList<>(memberIds.size());
            int activeCount = 0;
            int invalidCount = 0;
            for (Long sid : memberIds) {
                LlmServiceDO svc = serviceById.get(sid);
                LlmRouteGroupItemRespDTO.MemberModelItem m = new LlmRouteGroupItemRespDTO.MemberModelItem();
                m.setServiceId(sid);
                List<String> tagList = tagsByService.getOrDefault(sid, List.of());
                LlmServiceRouteProfileDO override = profilesByService.get(sid);
                boolean participate = override == null || !Integer.valueOf(0).equals(override.getParticipateInAuto());
                m.setParticipateInAuto(participate);
                m.setTagCodes(tagList);
                if (svc == null || Integer.valueOf(1).equals(svc.getDelFlag())) {
                    m.setName(svc != null && svc.getName() != null ? svc.getName() : ("已删除模型 (" + sid + ")"));
                    m.setProvider(svc == null ? null : svc.getProvider());
                    m.setModelName(svc == null ? null : svc.getModelName());
                    m.setMemberStatus(MEMBER_STATUS_DELETED);
                    invalidCount++;
                } else if (!Integer.valueOf(1).equals(svc.getStatus())) {
                    m.setName(svc.getName());
                    m.setProvider(svc.getProvider());
                    m.setModelName(svc.getModelName());
                    m.setMemberStatus(MEMBER_STATUS_DISABLED);
                    m.setEffectiveTier(resolveTier(svc, tagList, override, null));
                    invalidCount++;
                } else if (!capableChatIds.contains(sid)) {
                    m.setName(svc.getName());
                    m.setProvider(svc.getProvider());
                    m.setModelName(svc.getModelName());
                    m.setMemberStatus(MEMBER_STATUS_UNSUPPORTED);
                    invalidCount++;
                } else {
                    m.setName(svc.getName());
                    m.setProvider(svc.getProvider());
                    m.setModelName(svc.getModelName());
                    m.setMemberStatus(MEMBER_STATUS_ACTIVE);
                    m.setEffectiveTier(resolveTier(svc, tagList, override, pricePercentiles.get(sid)));
                    activeCount++;
                }
                members.add(m);
            }
            dto.setActiveModelCount(activeCount);
            dto.setInvalidModelCount(invalidCount);
            dto.setMembers(members);
            result.add(dto);
        }
        return result;
    }

    private String formatPolicyTimestamp(LlmRoutePolicyDO row) {
        if (row == null) {
            return null;
        }
        LocalDateTime ts = row.getUpdateTime() != null ? row.getUpdateTime() : row.getCreateTime();
        return ts == null ? null : ts.truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    private int resolveTier(LlmServiceDO svc,
                            List<String> tags,
                            LlmServiceRouteProfileDO override,
                            Double relativePricePercent) {
        RouteCandidateDescriptor descriptor = new RouteCandidateDescriptor(
                svc.getServiceId(),
                svc.getName(),
                svc.getProvider(),
                svc.getModelName(),
                svc.getProviderSettings(),
                svc.getContextWindow(),
                svc.getMaxOutputTokens(),
                svc.getRateLimitRpm(),
                svc.getRateLimitTpm(),
                Map.of(),
                Set.copyOf(new LinkedHashSet<>(tags)),
                override == null || !Integer.valueOf(0).equals(override.getParticipateInAuto()),
                override == null ? null : override.getCapabilityTier(),
                override == null ? null : override.getGeneralScore(),
                override == null ? null : override.getReasoningScore(),
                override == null ? null : override.getCodingScore(),
                override == null || override.getPriorityBoost() == null ? 0 : override.getPriorityBoost());
        ModelCapabilityProfile profile = profileResolver.resolve(descriptor, relativePricePercent);
        return profile.capabilityTier();
    }

    private void insertGroupMembers(Long tenantId, Long policyId, List<Long> serviceIds, LocalDateTime now) {
        if (serviceIds == null || serviceIds.isEmpty()) {
            return;
        }
        List<LlmRouteGroupModelDO> rows = new ArrayList<>(serviceIds.size());
        for (Long serviceId : serviceIds) {
            LlmRouteGroupModelDO link = new LlmRouteGroupModelDO();
            link.setTenantId(tenantId);
            link.setPolicyId(policyId);
            link.setServiceId(serviceId);
            link.setCreateTime(now);
            rows.add(link);
        }
        groupModelMapper.insertBatch(rows);
    }

    private void requireAllActiveOwnedServices(Long tenantId, List<Long> serviceIds) {
        if (serviceIds.isEmpty()) {
            return;
        }
        Long activeCount = serviceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0)
                .in(LlmServiceDO::getServiceId, serviceIds));
        if (activeCount == null || activeCount != serviceIds.size()) {
            throw new ClientException("所选候选模型包含不存在、已停用或不属于当前租户的服务，请刷新后重试",
                    LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }
        Set<Long> capableIds = eligibilityHelper.resolveTextGenerationCapableIds(serviceIds);
        if (capableIds.size() != serviceIds.size()) {
            throw new ClientException("所选候选模型包含不支持对话路由（Chat Completions / Responses）的服务，请移除后重试",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
    }

    private List<Long> normalizeServiceIds(List<Long> rawIds, boolean requireNonEmpty) {
        if (rawIds == null || rawIds.isEmpty()) {
            if (requireNonEmpty) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_GROUP_MODELS_EMPTY);
            }
            return List.of();
        }
        LinkedHashSet<Long> deduped = new LinkedHashSet<>();
        for (Long id : rawIds) {
            if (id == null || id <= 0L) {
                throw new ClientException("候选模型 ID 非法", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
            }
            deduped.add(id);
        }
        if (deduped.size() > MAX_MODELS_PER_GROUP) {
            throw new ClientException("单个路由组最多绑定 " + MAX_MODELS_PER_GROUP + " 个候选模型",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return List.copyOf(deduped);
    }

    private List<String> diffGroupFields(LlmRoutePolicyDO oldRow,
                                         String displayName,
                                         String description,
                                         boolean nextEnabled,
                                         RouteStrategy strategy,
                                         ComplexityTier minQualityTier,
                                         RouteWeights customWeights,
                                         LlmRouteGroupUpdateReqDTO req,
                                         UnpricedModelPolicy unpricedPolicy,
                                         List<Long> oldMemberIds,
                                         List<Long> newMemberIds) {
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(oldRow.getDisplayName(), displayName)) {
            changed.add("displayName");
        }
        if (!Objects.equals(oldRow.getDescription(), description)) {
            changed.add("description");
        }
        if (!Objects.equals(oldRow.getEnabled(), nextEnabled ? 1 : 0)) {
            changed.add("enabled");
        }
        if (!Objects.equals(oldRow.getDefaultStrategy(), strategy.name())) {
            changed.add("defaultStrategy");
        }
        if (!Objects.equals(oldRow.getMinQualityTier(), minQualityTier == null ? null : minQualityTier.name())) {
            changed.add("minQualityTier");
        }
        Integer wc = customWeights == null ? null : customWeights.capability();
        Integer wo = customWeights == null ? null : customWeights.cost();
        Integer wl = customWeights == null ? null : customWeights.latency();
        Integer wa = customWeights == null ? null : customWeights.availability();
        if (!Objects.equals(oldRow.getWeightCapability(), wc)
                || !Objects.equals(oldRow.getWeightCost(), wo)
                || !Objects.equals(oldRow.getWeightLatency(), wl)
                || !Objects.equals(oldRow.getWeightAvailability(), wa)) {
            changed.add("weights");
        }
        if (!Objects.equals(oldRow.getSessionStickinessEnabled(),
                Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0)
                || !Objects.equals(oldRow.getStickinessTtlSeconds(), req.getStickinessTtlSeconds())) {
            changed.add("sessionStickiness");
        }
        if (!Objects.equals(oldRow.getMaxFailoverAttempts(), req.getMaxFailoverAttempts())) {
            changed.add("maxFailoverAttempts");
        }
        if (!Objects.equals(oldRow.getUnpricedModelPolicy(), unpricedPolicy.name())) {
            changed.add("unpricedModelPolicy");
        }
        if (!new LinkedHashSet<>(oldMemberIds).equals(new LinkedHashSet<>(newMemberIds))) {
            changed.add("models");
        }
        return changed;
    }

    private void requireSmartRoutingEntitled(TenantSnapshot tenant) {
        if (tenant == null || !tenant.entitlement().smartRoutingEnabled()) {
            throw new ClientException("当前方案不支持智能模型路由能力，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    private String normalizeDisplayName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ClientException("路由组展示名称不能为空", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64) {
            throw new ClientException("路由组展示名称不能超过 64 字符", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return trimmed;
    }

    private String normalizeDescription(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 255) {
            throw new ClientException("路由组说明不能超过 255 字符", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return trimmed;
    }

    private RouteStrategy validateStrategy(String raw) {
        RouteStrategy strategy = RouteStrategy.parseOrNull(raw);
        if (strategy == null) {
            throw new ClientException("默认优化策略非法，仅支持 BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return strategy;
    }

    private ComplexityTier validateOptionalMinQualityTier(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        ComplexityTier tier = RoutePolicyResolver.parseMinQualityTierOrNull(raw);
        if (tier == null) {
            throw new ClientException("最低能力档位保底仅支持留空、L2_MODERATE 或 L3_COMPLEX",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return tier;
    }

    private UnpricedModelPolicy validateUnpricedPolicy(String raw) {
        UnpricedModelPolicy policy = UnpricedModelPolicy.parseOrNull(raw);
        if (policy == null) {
            throw new ClientException("未定价模型策略非法，仅支持 MEDIAN_FALLBACK / PENALIZE",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return policy;
    }

    private RouteWeights validateCustomWeights(Integer cap, Integer cost, Integer latency, Integer avail) {
        if (cap == null && cost == null && latency == null && avail == null) {
            return null;
        }
        if (cap == null || cost == null || latency == null || avail == null) {
            throw new ClientException("自定义四维权重须同时填写或全部留空",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        if (cap < 0 || cap > 100 || cost < 0 || cost > 100 || latency < 0 || latency > 100 || avail < 0 || avail > 100
                || cap + cost + latency + avail != RouteWeights.TOTAL_WEIGHT) {
            throw new ClientException("自定义四维权重须均为 0~100 整数且总和等于 100",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return new RouteWeights(cap, cost, latency, avail);
    }

    private void validateCommonBounds(Boolean enabled, Boolean stickiness, Integer ttl, Integer attempts) {
        if (enabled == null || stickiness == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        if (ttl == null || ttl < MIN_TTL_SECONDS || ttl > MAX_TTL_SECONDS) {
            throw new ClientException("会话粘性 TTL 须在 60~86400 秒之间",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        if (attempts == null || attempts < MIN_FAILOVER_ATTEMPTS || attempts > MAX_FAILOVER_ATTEMPTS) {
            throw new ClientException("最大候选尝试次数须在 1~5 之间",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
    }
}
