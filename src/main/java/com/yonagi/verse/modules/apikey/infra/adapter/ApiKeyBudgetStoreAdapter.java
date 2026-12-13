package com.yonagi.verse.modules.apikey.infra.adapter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetState;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetStorePort;
import com.yonagi.verse.modules.apikey.api.ApiKeyLookupPort;
import com.yonagi.verse.modules.apikey.infra.entity.ApiKeyDO;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * API Key 基础设施适配器，为预算域和用量域提供受控的锁读、状态标记及只读摘要查询。
 */
@Component
@RequiredArgsConstructor
public class ApiKeyBudgetStoreAdapter implements ApiKeyBudgetStorePort, ApiKeyLookupPort {

    private final ApiKeyMapper apiKeyMapper;

    @Override
    public ApiKeyBudgetState lockBudgetKey(Long tenantId, Long keyId) {
        return toBudgetState(apiKeyMapper.lockBudgetKey(tenantId, keyId));
    }

    @Override
    public ApiKeyBudgetState lockOwnedBudgetKey(Long tenantId, Long keyId, Long userId) {
        return toBudgetState(apiKeyMapper.lockOwnedBudgetKey(tenantId, keyId, userId));
    }

    @Override
    public void markCostDataReason(Long id, String reason) {
        apiKeyMapper.update(Wrappers.lambdaUpdate(ApiKeyDO.class)
                .eq(ApiKeyDO::getId, id)
                .set(ApiKeyDO::getCostDataReason, reason));
    }

    @Override
    public void clearCostDataReason(Long tenantId, Long keyId) {
        apiKeyMapper.update(Wrappers.lambdaUpdate(ApiKeyDO.class)
                .eq(ApiKeyDO::getTenantId, tenantId)
                .eq(ApiKeyDO::getApiKeyId, keyId)
                .set(ApiKeyDO::getCostDataReason, null));
    }

    @Override
    public Optional<ApiKeySummary> findKey(Long tenantId, Long apiKeyId) {
        ApiKeyDO key = apiKeyMapper.selectOne(Wrappers.lambdaQuery(ApiKeyDO.class)
                .eq(ApiKeyDO::getTenantId, tenantId)
                .eq(ApiKeyDO::getApiKeyId, apiKeyId));
        return Optional.ofNullable(key).map(ApiKeyBudgetStoreAdapter::toSummary);
    }

    @Override
    public List<ApiKeySummary> listTenantKeys(Long tenantId, Long ownerUserId) {
        LambdaQueryWrapper<ApiKeyDO> query = Wrappers.lambdaQuery(ApiKeyDO.class)
                .eq(ApiKeyDO::getTenantId, tenantId)
                .orderByAsc(ApiKeyDO::getName);
        if (ownerUserId != null) {
            query.eq(ApiKeyDO::getUserId, ownerUserId);
        }
        return apiKeyMapper.selectList(query).stream()
                .map(ApiKeyBudgetStoreAdapter::toSummary)
                .toList();
    }

    @Override
    public Map<Long, String> findKeyLabels(Long tenantId, Collection<Long> apiKeyIds) {
        if (apiKeyIds == null || apiKeyIds.isEmpty()) {
            return Map.of();
        }
        return apiKeyMapper.selectList(Wrappers.lambdaQuery(ApiKeyDO.class)
                        .select(ApiKeyDO::getApiKeyId, ApiKeyDO::getName, ApiKeyDO::getKeyPrefix)
                        .eq(ApiKeyDO::getTenantId, tenantId)
                        .in(ApiKeyDO::getApiKeyId, apiKeyIds))
                .stream()
                .collect(Collectors.toMap(
                        ApiKeyDO::getApiKeyId,
                        key -> key.getName() + " (" + key.getKeyPrefix() + ")",
                        (first, duplicate) -> first));
    }

    public static ApiKeyBudgetState toBudgetState(ApiKeyDO key) {
        if (key == null) {
            return null;
        }
        return new ApiKeyBudgetState()
                .setId(key.getId())
                .setApiKeyId(key.getApiKeyId())
                .setTenantId(key.getTenantId())
                .setUserId(key.getUserId())
                .setApiKeyHash(key.getApiKey())
                .setStatus(key.getStatus())
                .setExpiresAt(key.getExpiresAt())
                .setRateLimitRpm(key.getRateLimitRpm())
                .setRateLimitTpm(key.getRateLimitTpm())
                .setCostLimitEnabled(key.getCostLimitEnabled())
                .setCostLimitDailyFen(key.getCostLimitDailyFen())
                .setCostLimitWeeklyFen(key.getCostLimitWeeklyFen())
                .setCostLimitMonthlyFen(key.getCostLimitMonthlyFen())
                .setCostConfigVersion(key.getCostConfigVersion())
                .setCostDataReason(key.getCostDataReason());
    }

    public static void applyBudgetState(ApiKeyDO target, ApiKeyBudgetState state) {
        target.setCostLimitEnabled(state.getCostLimitEnabled());
        target.setCostLimitDailyFen(state.getCostLimitDailyFen());
        target.setCostLimitWeeklyFen(state.getCostLimitWeeklyFen());
        target.setCostLimitMonthlyFen(state.getCostLimitMonthlyFen());
        target.setCostConfigVersion(state.getCostConfigVersion());
        target.setCostDataReason(state.getCostDataReason());
    }

    private static ApiKeySummary toSummary(ApiKeyDO key) {
        return new ApiKeySummary(key.getApiKeyId(), key.getUserId(), key.getName(), key.getKeyPrefix());
    }
}
