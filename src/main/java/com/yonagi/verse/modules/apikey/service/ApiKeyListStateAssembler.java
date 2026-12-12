package com.yonagi.verse.modules.apikey.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.apikey.infra.entity.ApiKeyDO;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyListRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import com.yonagi.verse.modules.apikey.api.CostLimitConfig;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * API Key 列表稳定元数据加载与实时状态拼装器，打破缓存行为与 {@code ApiKeyService} 的类级环依赖。
 */
@Component
@RequiredArgsConstructor
public class ApiKeyListStateAssembler {

    private final TenantAccessPort tenantAccess;
    private final ApiKeyMapper apiKeyMapper;

    /** 缓存稳定的分页配置，不含 Key 哈希和高频最近使用时间，也不在读取中回写过期状态。 */
    @QueryCached(name = "ApiKeyServiceImpl.listApiKeys",
            keyPrefix = RedisKeyConstant.API_KEY_LIST_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_api_key"})
    public ApiKeyPageRespDTO listApiKeyMetadata(Long userId, Long tenantId, Integer pageNum, Integer pageSize) {
        tenantAccess.requireMember(userId, tenantId);
        int resolvedPage = pageNum == null ? 1 : pageNum;
        int resolvedSize = pageSize == null ? 10 : pageSize;
        PaginationPolicy.validate(resolvedPage, resolvedSize);
        Page<ApiKeyDO> page = apiKeyMapper.selectPage(
                new Page<>(resolvedPage, resolvedSize),
                Wrappers.lambdaQuery(ApiKeyDO.class)
                        .select(ApiKeyDO::getApiKeyId, ApiKeyDO::getName, ApiKeyDO::getKeyPrefix,
                                ApiKeyDO::getStatus, ApiKeyDO::getExpiresAt, ApiKeyDO::getRateLimitRpm,
                                ApiKeyDO::getRateLimitTpm, ApiKeyDO::getCreateTime,
                                ApiKeyDO::getCostLimitEnabled, ApiKeyDO::getCostLimitDailyFen,
                                ApiKeyDO::getCostLimitWeeklyFen, ApiKeyDO::getCostLimitMonthlyFen,
                                ApiKeyDO::getCostConfigVersion)
                        .eq(ApiKeyDO::getUserId, userId)
                        .eq(ApiKeyDO::getTenantId, tenantId)
                        .in(ApiKeyDO::getStatus, 1, 2)
                        .orderByDesc(ApiKeyDO::getCreateTime));
        List<ApiKeyListRespDTO> records = page.getRecords().stream()
                .map(ApiKeyListStateAssembler::toListRespDTO).toList();
        return new ApiKeyPageRespDTO(records, page.getTotal(), page.getPages(), resolvedPage, resolvedSize);
    }

    /** 元数据命中后仍显示最新使用时间与自然过期状态；复制响应，避免污染缓存内容。 */
    public ApiKeyPageRespDTO withCurrentListState(Long userId, Long tenantId, ApiKeyPageRespDTO metadata) {
        List<Long> ids = metadata.getRecords().stream().map(ApiKeyListRespDTO::getApiKeyId).toList();
        Map<Long, Date> lastUsed = new HashMap<>();
        if (!ids.isEmpty()) {
            apiKeyMapper.selectList(Wrappers.lambdaQuery(ApiKeyDO.class)
                    .select(ApiKeyDO::getApiKeyId, ApiKeyDO::getLastUsedAt)
                    .eq(ApiKeyDO::getUserId, userId)
                    .eq(ApiKeyDO::getTenantId, tenantId)
                    .in(ApiKeyDO::getApiKeyId, ids))
                    .forEach(key -> lastUsed.put(key.getApiKeyId(), key.getLastUsedAt()));
        }
        Date now = new Date();
        List<ApiKeyListRespDTO> records = metadata.getRecords().stream().map(record -> {
            ApiKeyListRespDTO current = new ApiKeyListRespDTO();
            BeanUtils.copyProperties(record, current);
            current.setLastUsedAt(lastUsed.get(record.getApiKeyId()));
            if (Integer.valueOf(1).equals(current.getStatus())
                    && current.getExpiresAt() != null && !current.getExpiresAt().after(now)) {
                current.setStatus(2);
            }
            return current;
        }).toList();
        return new ApiKeyPageRespDTO(records, metadata.getTotal(), metadata.getTotalPages(),
                metadata.getPage(), metadata.getPageSize());
    }

    public static CostLimitConfig toCostLimitConfig(ApiKeyDO key) {
        return CostLimitConfig.of(key.getCostLimitEnabled(), key.getCostLimitDailyFen(),
                key.getCostLimitWeeklyFen(), key.getCostLimitMonthlyFen(), key.getCostConfigVersion());
    }

    private static ApiKeyListRespDTO toListRespDTO(ApiKeyDO apiKeyDO) {
        ApiKeyListRespDTO dto = new ApiKeyListRespDTO();
        dto.setApiKeyId(apiKeyDO.getApiKeyId());
        dto.setName(apiKeyDO.getName());
        dto.setKeyPrefix(apiKeyDO.getKeyPrefix());
        dto.setStatus(apiKeyDO.getStatus());
        dto.setExpiresAt(apiKeyDO.getExpiresAt());
        dto.setRateLimitRpm(apiKeyDO.getRateLimitRpm());
        dto.setRateLimitTpm(apiKeyDO.getRateLimitTpm());
        dto.setCreateTime(apiKeyDO.getCreateTime());
        dto.setCostLimit(toCostLimitConfig(apiKeyDO));
        return dto;
    }
}
