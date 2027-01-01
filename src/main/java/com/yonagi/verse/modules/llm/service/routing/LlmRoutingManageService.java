package com.yonagi.verse.modules.llm.service.routing;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityAssessment;
import com.yonagi.verse.modules.llm.domain.routing.ComplexityTier;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfile;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.domain.routing.RouteCandidateDescriptor;
import com.yonagi.verse.modules.llm.domain.routing.RoutePolicyConfig;
import com.yonagi.verse.modules.llm.domain.routing.RouteStrategy;
import com.yonagi.verse.modules.llm.domain.routing.RouteWeights;
import com.yonagi.verse.modules.llm.domain.routing.UnpricedModelPolicy;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRoutePolicyUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmRouteSimulateRespDTO;
import com.yonagi.verse.modules.llm.web.dto.routing.LlmServiceRouteProfileUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.usage.api.BillingMode;
import com.yonagi.verse.modules.usage.api.PricingSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 租户智能模型路由控制面应用服务（策略读写、单模型画像覆写与 Dry-Run 模拟）。
 *
 * <p>写操作严格遵循平台全局锁序（{@code t_tenant FOR SHARE -> requireAdmin -> t_user FOR SHARE -> [t_llm_service FOR UPDATE]}），
 * 并在事务内强校验实时套餐权益 {@code smartRoutingEnabled}。</p>
 */
@Service
@RequiredArgsConstructor
public class LlmRoutingManageService {

    private static final int MIN_TTL_SECONDS = 60;
    private static final int MAX_TTL_SECONDS = 86400;
    private static final int MIN_FAILOVER_ATTEMPTS = 1;
    private static final int MAX_FAILOVER_ATTEMPTS = 5;
    private static final int MIN_TIER = 1;
    private static final int MAX_TIER = 4;
    private static final int MIN_SCORE = 0;
    private static final int MAX_SCORE = 100;
    private static final int MIN_PRIORITY_BOOST = -20;
    private static final int MAX_PRIORITY_BOOST = 20;
    private static final Set<String> VALID_REASONING_EFFORTS = Set.of("low", "medium", "high");
    private static final double EPSILON = 1.0E-9D;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantAccessPort tenantAccess;
    private final UserDirectoryPort userDirectory;
    private final TenantActivityPort activityRecorder;
    private final LlmRoutingProperties routingProperties;
    private final LlmRoutePolicyMapper policyMapper;
    private final LlmServiceRouteProfileMapper profileMapper;
    private final LlmServiceMapper serviceMapper;
    private final LlmMetadataService metadataService;
    private final PricingResolver pricingResolver;
    private final ModelCapabilityProfileResolver profileResolver;
    private final SmartModelRouter smartModelRouter;
    private final LlmRoutingShadowCoordinator shadowCoordinator;

    /**
     * 查询当前租户智能路由策略与全部启用模型的合并画像（控制面直读最新数据库状态，全套餐可读）。
     */
    public LlmRoutePolicyRespDTO getPolicy(Long userId, Long tenantId) {
        TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        LlmRoutePolicyDO row = loadPolicyRow(tenantId);
        return buildPolicyResp(tenant, row);
    }

    /**
     * 更新租户智能模型路由策略（管理员权限 + 付费套餐实时校验 + 乐观锁并发保护）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public LlmRoutePolicyRespDTO updatePolicy(Long userId, Long tenantId, LlmRoutePolicyUpdateReqDTO req) {
        if (req == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        RouteStrategy strategy = validateAndParseStrategy(req.getDefaultStrategy());
        ComplexityTier minQualityTier = validateAndParseOptionalMinQualityTier(req.getMinQualityTier());
        UnpricedModelPolicy unpricedPolicy = validateAndParseUnpricedPolicy(req.getUnpricedModelPolicy());
        RouteWeights customWeights = validateAndBuildCustomWeights(
                req.getWeightCapability(), req.getWeightCost(),
                req.getWeightLatency(), req.getWeightAvailability());
        validatePolicyBounds(req);

        TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        requireSmartRoutingEntitled(tenant);

        LlmRoutePolicyDO existing = loadPolicyRow(tenantId);
        long expectedVersion = req.getExpectedVersion();
        LocalDateTime now = LocalDateTime.now(SHANGHAI).truncatedTo(ChronoUnit.MILLIS);
        LlmRoutePolicyDO savedRow;
        List<String> changedFields;

        boolean nextDefaultGroupEnabled;
        if (existing == null) {
            if (expectedVersion != 0L) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT);
            }
            nextDefaultGroupEnabled = req.getDefaultGroupEnabled() == null || Boolean.TRUE.equals(req.getDefaultGroupEnabled());
            LlmRoutePolicyDO insertRow = new LlmRoutePolicyDO();
            insertRow.setPolicyId(SnowflakeIdUtil.nextId());
            insertRow.setTenantId(tenantId);
            insertRow.setRouteAlias(RouteAliasResolver.AUTO_ALIAS);
            applyPolicyFields(insertRow, req, nextDefaultGroupEnabled, strategy, minQualityTier,
                    unpricedPolicy, customWeights, userId);
            insertRow.setVersion(1L);
            insertRow.setCreateTime(now);
            insertRow.setUpdateTime(now);
            try {
                policyMapper.insert(insertRow);
            } catch (DuplicateKeyException e) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT);
            }
            savedRow = insertRow;
            changedFields = List.of("enabled", "defaultGroupEnabled", "defaultStrategy", "weights",
                    "sessionStickiness", "maxFailoverAttempts", "unpricedModelPolicy", "shadowModeEnabled");
        } else {
            nextDefaultGroupEnabled = req.getDefaultGroupEnabled() != null
                    ? Boolean.TRUE.equals(req.getDefaultGroupEnabled())
                    : !Integer.valueOf(0).equals(existing.getDefaultGroupEnabled());
            changedFields = diffPolicyFields(existing, req, nextDefaultGroupEnabled, strategy, minQualityTier,
                    unpricedPolicy, customWeights);
            int updated = policyMapper.update(null, Wrappers.lambdaUpdate(LlmRoutePolicyDO.class)
                    .eq(LlmRoutePolicyDO::getId, existing.getId())
                    .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                    .eq(LlmRoutePolicyDO::getVersion, expectedVersion)
                    .set(LlmRoutePolicyDO::getEnabled, Boolean.TRUE.equals(req.getEnabled()) ? 1 : 0)
                    .set(LlmRoutePolicyDO::getDefaultGroupEnabled, nextDefaultGroupEnabled ? 1 : 0)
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
                    .set(LlmRoutePolicyDO::getShadowModeEnabled, Boolean.TRUE.equals(req.getShadowModeEnabled()) ? 1 : 0)
                    .set(LlmRoutePolicyDO::getVersion, expectedVersion + 1L)
                    .set(LlmRoutePolicyDO::getUpdatedBy, userId)
                    .set(LlmRoutePolicyDO::getUpdateTime, now));
            if (updated == 0) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_POLICY_VERSION_CONFLICT);
            }
            applyPolicyFields(existing, req, nextDefaultGroupEnabled, strategy, minQualityTier,
                    unpricedPolicy, customWeights, userId);
            existing.setVersion(expectedVersion + 1L);
            existing.setUpdateTime(now);
            savedRow = existing;
        }

        if (!changedFields.isEmpty()) {
            activityRecorder.record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_ROUTING_POLICY_UPDATED)
                    .actor(userId)
                    .target(TenantActivityTargetType.TENANT, tenantId, tenant.name())
                    .detail("changedFields", changedFields));
        }

        boolean shadowActive = Boolean.TRUE.equals(req.getEnabled())
                && nextDefaultGroupEnabled
                && Boolean.TRUE.equals(req.getShadowModeEnabled());
        notifyShadowStateAfterCommit(tenantId, shadowActive);
        return buildPolicyResp(tenant, savedRow);
    }

    /**
     * 更新单个 LLM 服务的路由参与状态与能力画像覆写（管理员权限 + 付费套餐实时校验 + 跨租户防探测）。
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean updateModelProfile(Long userId,
                                      Long tenantId,
                                      Long serviceId,
                                      LlmServiceRouteProfileUpdateReqDTO req) {
        if (serviceId == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_ID_IS_NULL);
        }
        validateProfileRequest(req);

        TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        requireSmartRoutingEntitled(tenant);

        Long lockedServiceId = serviceMapper.lockByServiceId(tenantId, serviceId);
        LlmServiceDO service = lockedServiceId == null ? null : serviceMapper.selectOne(
                Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getServiceId, serviceId)
                        .eq(LlmServiceDO::getDelFlag, 0));
        if (service == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }

        LlmServiceRouteProfileDO existing = profileMapper.selectOne(
                Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                        .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                        .eq(LlmServiceRouteProfileDO::getServiceId, serviceId));

        LlmServiceRouteProfileDO profile = new LlmServiceRouteProfileDO();
        profile.setTenantId(tenantId);
        profile.setServiceId(serviceId);
        profile.setParticipateInAuto(Boolean.TRUE.equals(req.getParticipateInAuto()) ? 1 : 0);
        profile.setCapabilityTier(req.getCapabilityTier());
        profile.setGeneralScore(req.getGeneralScore());
        profile.setReasoningScore(req.getReasoningScore());
        profile.setCodingScore(req.getCodingScore());
        profile.setPriorityBoost(req.getPriorityBoost());
        profile.setUpdatedBy(userId);
        profileMapper.upsert(profile);

        List<String> changedFields = diffProfileFields(existing, profile);
        if (!changedFields.isEmpty()) {
            activityRecorder.record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_ROUTE_PROFILE_UPDATED)
                    .actor(userId)
                    .target(TenantActivityTargetType.LLM_SERVICE, service.getServiceId(), service.getName())
                    .detail("changedFields", changedFields));
        }
        return Boolean.TRUE;
    }

    /**
     * 只读 Dry-Run 智能路由模拟评估（零上游调用、零限流与预算副作用）。
     */
    public LlmRouteSimulateRespDTO simulate(Long userId, Long tenantId, LlmRouteSimulateReqDTO req) {
        if (req == null || req.getPrompt() == null || req.getPrompt().isBlank()) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        TenantSnapshot tenant = tenantAccess.requireMember(userId, tenantId);
        requireSmartRoutingEntitled(tenant);

        ModelOperation operation = parseSimulateOperation(req.getOperation());
        RouteStrategy overrideStrategy = parseOptionalStrategy(req.getStrategy());
        String reasoningEffort = normalizeOptionalReasoningEffort(req.getReasoningEffort());
        String requestedAlias = (req.getRouteAlias() == null || req.getRouteAlias().isBlank())
                ? RouteAliasResolver.AUTO_ALIAS : req.getRouteAlias().trim();
        String syntheticBody = buildSyntheticRequestBody(operation, req, reasoningEffort, requestedAlias);

        SmartModelRouter.SimulationOutcome outcome = RouteAliasResolver.AUTO_ALIAS.equalsIgnoreCase(requestedAlias)
                ? smartModelRouter.simulate(tenant, operation, syntheticBody, overrideStrategy, Instant.now())
                : smartModelRouter.simulate(tenant, operation, syntheticBody, requestedAlias, overrideStrategy, Instant.now());
        return toSimulateResp(operation, requestedAlias, outcome);
    }

    private LlmRoutePolicyRespDTO buildPolicyResp(TenantSnapshot tenant, LlmRoutePolicyDO row) {
        boolean entitled = tenant.entitlement().smartRoutingEnabled();
        RoutePolicyConfig effectiveConfig = smartModelRouter.toPolicyConfig(row);
        RouteWeights effectiveWeights = effectiveConfig.resolveWeights(effectiveConfig.defaultStrategy(), false);

        LlmRoutePolicyRespDTO dto = new LlmRoutePolicyRespDTO();
        dto.setEntitled(entitled);
        dto.setGlobalEnabled(routingProperties.isEnabled());
        dto.setPolicyId(row == null ? null : row.getPolicyId());
        dto.setRouteAlias(RouteAliasResolver.AUTO_ALIAS);
        dto.setEnabled(entitled && effectiveConfig.enabled());
        dto.setDefaultGroupEnabled(entitled && effectiveConfig.defaultGroupEnabled());
        dto.setDefaultStrategy(effectiveConfig.defaultStrategy().name());
        dto.setMinQualityTier(effectiveConfig.minQualityTier() == null ? null : effectiveConfig.minQualityTier().name());
        dto.setWeightCapability(effectiveConfig.customWeights() == null ? null : effectiveConfig.customWeights().capability());
        dto.setWeightCost(effectiveConfig.customWeights() == null ? null : effectiveConfig.customWeights().cost());
        dto.setWeightLatency(effectiveConfig.customWeights() == null ? null : effectiveConfig.customWeights().latency());
        dto.setWeightAvailability(effectiveConfig.customWeights() == null ? null : effectiveConfig.customWeights().availability());
        dto.setEffectiveWeightCapability(effectiveWeights.capability());
        dto.setEffectiveWeightCost(effectiveWeights.cost());
        dto.setEffectiveWeightLatency(effectiveWeights.latency());
        dto.setEffectiveWeightAvailability(effectiveWeights.availability());
        dto.setSessionStickinessEnabled(effectiveConfig.sessionStickinessEnabled());
        dto.setStickinessTtlSeconds(effectiveConfig.stickinessTtlSeconds());
        dto.setMaxFailoverAttempts(effectiveConfig.maxFailoverAttempts());
        dto.setUnpricedModelPolicy(effectiveConfig.unpricedModelPolicy().name());
        dto.setShadowModeEnabled(entitled && effectiveConfig.shadowModeEnabled());
        dto.setVersion(effectiveConfig.version());
        dto.setUpdatedAt(formatPolicyTimestamp(row));
        dto.setModels(loadModelProfileViews(tenant.tenantId()));
        return dto;
    }

    private String formatPolicyTimestamp(LlmRoutePolicyDO row) {
        if (row == null) {
            return null;
        }
        LocalDateTime ts = row.getUpdateTime() != null ? row.getUpdateTime() : row.getCreateTime();
        return ts == null ? null : ts.truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    private List<LlmRoutePolicyRespDTO.ModelRouteProfileItem> loadModelProfileViews(Long tenantId) {
        List<LlmServiceDO> services = serviceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (services == null || services.isEmpty()) {
            return List.of();
        }
        services.sort(Comparator.comparing(LlmServiceDO::getServiceId));
        List<Long> serviceIds = services.stream().map(LlmServiceDO::getServiceId).toList();
        Map<Long, List<String>> tagsByService = metadataService.tagsByServiceIds(serviceIds);
        Map<Long, LlmServiceRouteProfileDO> profilesByService = new HashMap<>();
        List<LlmServiceRouteProfileDO> rows = profileMapper.selectList(
                Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                        .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                        .in(LlmServiceRouteProfileDO::getServiceId, serviceIds));
        if (rows != null) {
            for (LlmServiceRouteProfileDO row : rows) {
                profilesByService.put(row.getServiceId(), row);
            }
        }

        Map<Long, PricingSnapshot> pricingByService = pricingResolver.resolveBatch(tenantId, serviceIds, Instant.now());
        Map<Long, Double> pricePercentiles = computeRepresentativePricePercentiles(serviceIds, pricingByService);

        List<LlmRoutePolicyRespDTO.ModelRouteProfileItem> items = new ArrayList<>(services.size());
        for (LlmServiceDO service : services) {
            Long sid = service.getServiceId();
            List<String> tagList = tagsByService.getOrDefault(sid, List.of());
            LlmServiceRouteProfileDO override = profilesByService.get(sid);
            boolean participate = override == null || !Integer.valueOf(0).equals(override.getParticipateInAuto());
            int boost = override == null || override.getPriorityBoost() == null ? 0 : override.getPriorityBoost();
            RouteCandidateDescriptor descriptor = new RouteCandidateDescriptor(
                    sid,
                    service.getName(),
                    service.getProvider(),
                    service.getModelName(),
                    service.getProviderSettings(),
                    service.getContextWindow(),
                    service.getMaxOutputTokens(),
                    service.getRateLimitRpm(),
                    service.getRateLimitTpm(),
                    Map.of(),
                    Set.copyOf(new LinkedHashSet<>(tagList)),
                    participate,
                    override == null ? null : override.getCapabilityTier(),
                    override == null ? null : override.getGeneralScore(),
                    override == null ? null : override.getReasoningScore(),
                    override == null ? null : override.getCodingScore(),
                    boost);
            ModelCapabilityProfile resolved = profileResolver.resolve(descriptor, pricePercentiles.get(sid));

            LlmRoutePolicyRespDTO.ModelRouteProfileItem item = new LlmRoutePolicyRespDTO.ModelRouteProfileItem();
            item.setServiceId(sid);
            item.setName(service.getName());
            item.setProvider(service.getProvider());
            item.setModelName(service.getModelName());
            item.setStatus(service.getStatus());
            item.setParticipateInAuto(participate);
            item.setEffectiveTier(resolved.capabilityTier());
            item.setEffectiveGeneralScore(resolved.generalScore());
            item.setEffectiveReasoningScore(resolved.reasoningScore());
            item.setEffectiveCodingScore(resolved.codingScore());
            item.setEffectiveSpeedScore(resolved.speedScore());
            item.setProfileSource(resolved.profileSource());
            item.setOverrideTier(override == null ? null : override.getCapabilityTier());
            item.setOverrideGeneralScore(override == null ? null : override.getGeneralScore());
            item.setOverrideReasoningScore(override == null ? null : override.getReasoningScore());
            item.setOverrideCodingScore(override == null ? null : override.getCodingScore());
            item.setPriorityBoost(boost);
            item.setTagCodes(tagList);
            items.add(item);
        }
        return items;
    }

    private Map<Long, Double> computeRepresentativePricePercentiles(List<Long> serviceIds,
                                                                    Map<Long, PricingSnapshot> pricingByService) {
        Map<Long, Double> representative = new HashMap<>();
        List<Double> values = new ArrayList<>();
        for (Long sid : serviceIds) {
            PricingSnapshot snapshot = pricingByService == null ? null : pricingByService.get(sid);
            if (snapshot == null || !snapshot.priced()) {
                continue;
            }
            Double rep = null;
            if (snapshot.billingMode() == BillingMode.REQUEST && snapshot.requestPriceFen() != null) {
                rep = snapshot.requestPriceFen().doubleValue();
            } else if (snapshot.cacheMissInputPriceFen() != null && snapshot.outputPriceFen() != null) {
                BigDecimal blended = snapshot.cacheMissInputPriceFen()
                        .add(snapshot.outputPriceFen().multiply(BigDecimal.valueOf(2)));
                rep = blended.doubleValue();
            }
            if (rep != null) {
                representative.put(sid, rep);
                values.add(rep);
            }
        }
        Map<Long, Double> ranks = new HashMap<>();
        if (values.size() <= 1) {
            return ranks;
        }
        values.sort(Double::compareTo);
        double min = values.getFirst();
        double max = values.getLast();
        if (Math.abs(max - min) < EPSILON) {
            return ranks;
        }
        representative.forEach((sid, val) -> ranks.put(sid, Math.max(0.0D, Math.min(1.0D, (val - min) / (max - min)))));
        return ranks;
    }

    private LlmRouteSimulateRespDTO toSimulateResp(ModelOperation operation,
                                                   String requestedAlias,
                                                   SmartModelRouter.SimulationOutcome outcome) {
        LlmRouteSimulateRespDTO dto = new LlmRouteSimulateRespDTO();
        dto.setOperation(operation.name());
        String normalizedAlias = outcome.policy() != null && outcome.policy().isCustomGroup()
                ? outcome.policy().routeAlias()
                : requestedAlias.toLowerCase(Locale.ROOT);
        dto.setRouteAlias(normalizedAlias);
        dto.setRouteGroupName(outcome.policy() == null ? null : outcome.policy().displayName());
        dto.setMinQualityTier(outcome.policy() == null || outcome.policy().minQualityTier() == null
                ? null : outcome.policy().minQualityTier().name());
        dto.setEffectiveStrategy(outcome.effectiveStrategy().name());
        dto.setWeightCapability(outcome.effectiveWeights().capability());
        dto.setWeightCost(outcome.effectiveWeights().cost());
        dto.setWeightLatency(outcome.effectiveWeights().latency());
        dto.setWeightAvailability(outcome.effectiveWeights().availability());
        dto.setComplexityTier(outcome.assessment().tier().name());
        dto.setTaskDomain(outcome.assessment().domain().name());
        dto.setRawComplexityScore(outcome.assessment().rawScore());
        dto.setConfidence(outcome.assessment().confidence());
        dto.setEscalated(outcome.assessment().escalated());
        dto.setEstimatedInputTokens(outcome.requestProfile().estimatedInputTokens());
        dto.setRequiredTags(List.copyOf(outcome.requestProfile().requiredTags()));
        dto.setRouteLatencyMs(outcome.routeLatencyMs());
        LlmRoutingProperties.ClassifierMode mode = routingProperties != null
                && routingProperties.getClassifier() != null
                && routingProperties.getClassifier().getMode() != null
                ? routingProperties.getClassifier().getMode()
                : LlmRoutingProperties.ClassifierMode.HEURISTIC;
        dto.setClassifierMode(mode.name());
        dto.setClassificationSource(outcome.assessment().source().name());
        dto.setClassifyLatencyMs(outcome.assessment().classifyLatencyMs());
        if (outcome.assessment().semantic() != null) {
            ComplexityAssessment.SemanticDiagnostic sem = outcome.assessment().semantic();
            LlmRouteSimulateRespDTO.SemanticInsightItem insight = new LlmRouteSimulateRespDTO.SemanticInsightItem();
            insight.setObservedOnly(sem.observedOnly());
            insight.setHeuristicTier(sem.heuristicTier() == null ? null : sem.heuristicTier().name());
            insight.setHeuristicDomain(sem.heuristicDomain() == null ? null : sem.heuristicDomain().name());
            insight.setSemanticTier(sem.semanticTier() == null ? null : sem.semanticTier().name());
            insight.setSemanticDomain(sem.semanticDomain() == null ? null : sem.semanticDomain().name());
            insight.setAgreedWithHeuristic(sem.agreedWithHeuristic());
            insight.setTopSimilarity(sem.topSimilarity());
            insight.setTierProbability(sem.tierProbability());
            insight.setMargin(sem.margin());
            insight.setMatchedAnchorId(sem.matchedAnchorId());
            insight.setMatchedAnchorCategory(sem.matchedAnchorCategory());
            insight.setAbstained(sem.abstained());
            dto.setSemanticInsight(insight);
        }

        List<LlmRouteSimulateRespDTO.RankedCandidateItem> ranked = new ArrayList<>(outcome.rankedCandidates().size());
        int rank = 1;
        for (RoutingPlan.PlannedCandidate pc : outcome.rankedCandidates()) {
            MultiObjectiveRouteScorer.ScoredCandidate sc = pc.scored();
            LlmRouteSimulateRespDTO.RankedCandidateItem item = new LlmRouteSimulateRespDTO.RankedCandidateItem();
            item.setRank(rank++);
            item.setServiceId(pc.service().getServiceId());
            item.setModelAlias(pc.service().getName());
            item.setProvider(pc.service().getProvider());
            item.setModelName(pc.service().getModelName());
            item.setUpstreamProtocol(pc.protocol() == null ? null : pc.protocol().name());
            item.setEffectiveTier(sc.profile().capabilityTier());
            item.setProfileSource(sc.profile().profileSource());
            item.setEffectiveCapability(sc.effectiveCapability());
            item.setEstimatedCostFen(sc.estimatedCostFen());
            item.setUnpriced(sc.unpriced());
            item.setCapabilityScore(sc.capabilityScore());
            item.setCostScore(sc.costScore());
            item.setLatencyScore(sc.latencyScore());
            item.setAvailabilityScore(sc.availabilityScore());
            item.setPriorityBoost(sc.profile().priorityBoost());
            item.setTotalScore(sc.totalScore());
            item.setQualityGateRelaxed(sc.qualityGateRelaxed());
            ranked.add(item);
        }
        dto.setRankedCandidates(ranked);

        List<LlmRouteSimulateRespDTO.RejectedCandidateItem> rejected =
                new ArrayList<>(outcome.rejectedCandidates().size());
        for (HardConstraintFilter.RejectedCandidate rc : outcome.rejectedCandidates()) {
            LlmRouteSimulateRespDTO.RejectedCandidateItem item = new LlmRouteSimulateRespDTO.RejectedCandidateItem();
            item.setServiceId(rc.serviceId());
            item.setModelAlias(rc.modelAlias());
            item.setReason(rc.reason());
            item.setRuntimeOnly(rc.runtimeOnly());
            rejected.add(item);
        }
        dto.setRejectedCandidates(rejected);
        return dto;
    }

    private String buildSyntheticRequestBody(ModelOperation operation,
                                             LlmRouteSimulateReqDTO req,
                                             String reasoningEffort,
                                             String requestedAlias) {
        JSONObject root = new JSONObject();
        root.put("model", requestedAlias);
        if (Boolean.TRUE.equals(req.getStream())) {
            root.put("stream", true);
        }
        if (operation == ModelOperation.RESPONSES) {
            if (req.getSystemPrompt() != null && !req.getSystemPrompt().isBlank()) {
                root.put("instructions", req.getSystemPrompt());
            }
            if (Boolean.TRUE.equals(req.getHasImage())) {
                JSONArray content = new JSONArray();
                content.add(JSONObject.of("type", "input_text", "text", req.getPrompt()));
                content.add(JSONObject.of("type", "input_image", "image_url", "https://example.invalid/sim.png"));
                JSONArray input = new JSONArray();
                input.add(JSONObject.of("role", "user", "content", content));
                root.put("input", input);
            } else {
                root.put("input", req.getPrompt());
            }
            if (Boolean.TRUE.equals(req.getStructuredOutput())) {
                root.put("text", JSONObject.of("format", JSONObject.of("type", "json_object")));
            }
            if (reasoningEffort != null) {
                root.put("reasoning", JSONObject.of("effort", reasoningEffort));
            }
            if (req.getMaxOutputTokens() != null) {
                root.put("max_output_tokens", req.getMaxOutputTokens());
            }
        } else {
            JSONArray messages = new JSONArray();
            if (req.getSystemPrompt() != null && !req.getSystemPrompt().isBlank()) {
                messages.add(JSONObject.of("role", "system", "content", req.getSystemPrompt()));
            }
            if (Boolean.TRUE.equals(req.getHasImage())) {
                JSONArray parts = new JSONArray();
                parts.add(JSONObject.of("type", "text", "text", req.getPrompt()));
                parts.add(JSONObject.of("type", "image_url",
                        "image_url", JSONObject.of("url", "https://example.invalid/sim.png")));
                messages.add(JSONObject.of("role", "user", "content", parts));
            } else {
                messages.add(JSONObject.of("role", "user", "content", req.getPrompt()));
            }
            root.put("messages", messages);
            if (Boolean.TRUE.equals(req.getStructuredOutput())) {
                root.put("response_format", JSONObject.of("type", "json_object"));
            }
            if (reasoningEffort != null) {
                root.put("reasoning_effort", reasoningEffort);
            }
            if (req.getMaxOutputTokens() != null) {
                root.put("max_tokens", req.getMaxOutputTokens());
            }
        }
        if (Boolean.TRUE.equals(req.getHasTools())) {
            JSONArray tools = new JSONArray();
            tools.add(JSONObject.of("type", "function",
                    "function", JSONObject.of("name", "simulate_tool",
                            "parameters", JSONObject.of("type", "object"))));
            root.put("tools", tools);
        }
        return root.toJSONString();
    }

    private LlmRoutePolicyDO loadPolicyRow(Long tenantId) {
        return policyMapper.selectOne(Wrappers.lambdaQuery(LlmRoutePolicyDO.class)
                .eq(LlmRoutePolicyDO::getTenantId, tenantId)
                .eq(LlmRoutePolicyDO::getRouteAlias, RouteAliasResolver.AUTO_ALIAS));
    }

    private void applyPolicyFields(LlmRoutePolicyDO target,
                                   LlmRoutePolicyUpdateReqDTO req,
                                   boolean defaultGroupEnabled,
                                   RouteStrategy strategy,
                                   ComplexityTier minQualityTier,
                                   UnpricedModelPolicy unpricedPolicy,
                                   RouteWeights customWeights,
                                   Long userId) {
        target.setEnabled(Boolean.TRUE.equals(req.getEnabled()) ? 1 : 0);
        target.setDefaultGroupEnabled(defaultGroupEnabled ? 1 : 0);
        target.setDefaultStrategy(strategy.name());
        target.setMinQualityTier(minQualityTier == null ? null : minQualityTier.name());
        target.setWeightCapability(customWeights == null ? null : customWeights.capability());
        target.setWeightCost(customWeights == null ? null : customWeights.cost());
        target.setWeightLatency(customWeights == null ? null : customWeights.latency());
        target.setWeightAvailability(customWeights == null ? null : customWeights.availability());
        target.setSessionStickinessEnabled(Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0);
        target.setStickinessTtlSeconds(req.getStickinessTtlSeconds());
        target.setMaxFailoverAttempts(req.getMaxFailoverAttempts());
        target.setUnpricedModelPolicy(unpricedPolicy.name());
        target.setShadowModeEnabled(Boolean.TRUE.equals(req.getShadowModeEnabled()) ? 1 : 0);
        target.setUpdatedBy(userId);
    }

    private List<String> diffPolicyFields(LlmRoutePolicyDO oldRow,
                                          LlmRoutePolicyUpdateReqDTO req,
                                          boolean defaultGroupEnabled,
                                          RouteStrategy strategy,
                                          ComplexityTier minQualityTier,
                                          UnpricedModelPolicy unpricedPolicy,
                                          RouteWeights customWeights) {
        List<String> fields = new ArrayList<>();
        if (!Objects.equals(oldRow.getEnabled(), Boolean.TRUE.equals(req.getEnabled()) ? 1 : 0)) {
            fields.add("enabled");
        }
        int oldDefaultGroup = Integer.valueOf(0).equals(oldRow.getDefaultGroupEnabled()) ? 0 : 1;
        if (oldDefaultGroup != (defaultGroupEnabled ? 1 : 0)) {
            fields.add("defaultGroupEnabled");
        }
        if (!Objects.equals(oldRow.getDefaultStrategy(), strategy.name())) {
            fields.add("defaultStrategy");
        }
        String nextMinTier = minQualityTier == null ? null : minQualityTier.name();
        if (!Objects.equals(oldRow.getMinQualityTier(), nextMinTier)) {
            fields.add("minQualityTier");
        }
        Integer wc = customWeights == null ? null : customWeights.capability();
        Integer wo = customWeights == null ? null : customWeights.cost();
        Integer wl = customWeights == null ? null : customWeights.latency();
        Integer wa = customWeights == null ? null : customWeights.availability();
        if (!Objects.equals(oldRow.getWeightCapability(), wc)
                || !Objects.equals(oldRow.getWeightCost(), wo)
                || !Objects.equals(oldRow.getWeightLatency(), wl)
                || !Objects.equals(oldRow.getWeightAvailability(), wa)) {
            fields.add("weights");
        }
        if (!Objects.equals(oldRow.getSessionStickinessEnabled(),
                Boolean.TRUE.equals(req.getSessionStickinessEnabled()) ? 1 : 0)
                || !Objects.equals(oldRow.getStickinessTtlSeconds(), req.getStickinessTtlSeconds())) {
            fields.add("sessionStickiness");
        }
        if (!Objects.equals(oldRow.getMaxFailoverAttempts(), req.getMaxFailoverAttempts())) {
            fields.add("maxFailoverAttempts");
        }
        if (!Objects.equals(oldRow.getUnpricedModelPolicy(), unpricedPolicy.name())) {
            fields.add("unpricedModelPolicy");
        }
        if (!Objects.equals(oldRow.getShadowModeEnabled(), Boolean.TRUE.equals(req.getShadowModeEnabled()) ? 1 : 0)) {
            fields.add("shadowModeEnabled");
        }
        return fields;
    }

    private List<String> diffProfileFields(LlmServiceRouteProfileDO oldRow, LlmServiceRouteProfileDO next) {
        if (oldRow == null) {
            return List.of("participateInAuto", "capabilityProfile", "priorityBoost");
        }
        List<String> fields = new ArrayList<>();
        if (!Objects.equals(oldRow.getParticipateInAuto(), next.getParticipateInAuto())) {
            fields.add("participateInAuto");
        }
        if (!Objects.equals(oldRow.getCapabilityTier(), next.getCapabilityTier())
                || !Objects.equals(oldRow.getGeneralScore(), next.getGeneralScore())
                || !Objects.equals(oldRow.getReasoningScore(), next.getReasoningScore())
                || !Objects.equals(oldRow.getCodingScore(), next.getCodingScore())) {
            fields.add("capabilityProfile");
        }
        if (!Objects.equals(oldRow.getPriorityBoost(), next.getPriorityBoost())) {
            fields.add("priorityBoost");
        }
        return fields;
    }

    private void notifyShadowStateAfterCommit(Long tenantId, boolean shadowActive) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    shadowCoordinator.updateLocalTenantState(tenantId, shadowActive);
                }
            });
        } else {
            shadowCoordinator.updateLocalTenantState(tenantId, shadowActive);
        }
    }

    private void requireSmartRoutingEntitled(TenantSnapshot tenant) {
        if (tenant == null || !tenant.entitlement().smartRoutingEnabled()) {
            throw new ClientException("当前方案不支持智能模型路由能力，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    private RouteStrategy validateAndParseStrategy(String raw) {
        RouteStrategy strategy = RouteStrategy.parseOrNull(raw);
        if (strategy == null) {
            throw new ClientException("默认优化策略非法，仅支持 BALANCED / COST_FIRST / QUALITY_FIRST / LATENCY_FIRST",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return strategy;
    }

    private RouteStrategy parseOptionalStrategy(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return validateAndParseStrategy(raw);
    }

    private ComplexityTier validateAndParseOptionalMinQualityTier(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        ComplexityTier tier = SmartModelRouter.parseMinQualityTierOrNull(raw);
        if (tier == null) {
            throw new ClientException("最低能力档位保底仅支持留空、L2_MODERATE 或 L3_COMPLEX",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return tier;
    }

    private UnpricedModelPolicy validateAndParseUnpricedPolicy(String raw) {
        UnpricedModelPolicy policy = UnpricedModelPolicy.parseOrNull(raw);
        if (policy == null) {
            throw new ClientException("未定价模型策略非法，仅支持 MEDIAN_FALLBACK / PENALIZE",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return policy;
    }

    private RouteWeights validateAndBuildCustomWeights(Integer cap, Integer cost, Integer latency, Integer avail) {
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

    private void validatePolicyBounds(LlmRoutePolicyUpdateReqDTO req) {
        if (req.getEnabled() == null || req.getSessionStickinessEnabled() == null
                || req.getShadowModeEnabled() == null || req.getExpectedVersion() == null
                || req.getExpectedVersion() < 0L) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        Integer ttl = req.getStickinessTtlSeconds();
        if (ttl == null || ttl < MIN_TTL_SECONDS || ttl > MAX_TTL_SECONDS) {
            throw new ClientException("会话粘性 TTL 须在 60~86400 秒之间",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        Integer attempts = req.getMaxFailoverAttempts();
        if (attempts == null || attempts < MIN_FAILOVER_ATTEMPTS || attempts > MAX_FAILOVER_ATTEMPTS) {
            throw new ClientException("最大候选尝试次数须在 1~5 之间",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
    }

    private void validateProfileRequest(LlmServiceRouteProfileUpdateReqDTO req) {
        if (req == null || req.getParticipateInAuto() == null || req.getPriorityBoost() == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        if (req.getCapabilityTier() != null
                && (req.getCapabilityTier() < MIN_TIER || req.getCapabilityTier() > MAX_TIER)) {
            throw new ClientException("能力档位须在 1~4 之间", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        validateOptionalScore(req.getGeneralScore(), "通用能力分");
        validateOptionalScore(req.getReasoningScore(), "推理能力分");
        validateOptionalScore(req.getCodingScore(), "代码能力分");
        if (req.getPriorityBoost() < MIN_PRIORITY_BOOST || req.getPriorityBoost() > MAX_PRIORITY_BOOST) {
            throw new ClientException("优先级偏置须在 -20~+20 之间", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
    }

    private void validateOptionalScore(Integer value, String label) {
        if (value != null && (value < MIN_SCORE || value > MAX_SCORE)) {
            throw new ClientException(label + "须在 0~100 之间", LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
    }

    private ModelOperation parseSimulateOperation(String raw) {
        if (raw == null || raw.isBlank()) {
            return ModelOperation.CHAT_COMPLETIONS;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (ModelOperation.CHAT_COMPLETIONS.name().equals(normalized)) {
            return ModelOperation.CHAT_COMPLETIONS;
        }
        if (ModelOperation.RESPONSES.name().equals(normalized)) {
            return ModelOperation.RESPONSES;
        }
        throw new ClientException("模拟操作仅支持 CHAT_COMPLETIONS 或 RESPONSES",
                LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
    }

    private String normalizeOptionalReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_REASONING_EFFORTS.contains(normalized)) {
            throw new ClientException("reasoningEffort 仅支持 low / medium / high",
                    LlmManageErrorCodeEnum.LLM_ROUTING_PARAM_INVALID);
        }
        return normalized;
    }
}
