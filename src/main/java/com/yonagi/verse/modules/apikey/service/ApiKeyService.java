package com.yonagi.verse.modules.apikey.service;

import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;

import cn.hutool.crypto.digest.DigestUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetPort;
import com.yonagi.verse.modules.apikey.api.ApiKeyBudgetState;
import com.yonagi.verse.modules.apikey.api.ApiKeyCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.ApiKeyErrorCodeEnum;
import com.yonagi.verse.modules.apikey.infra.adapter.ApiKeyBudgetStoreAdapter;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.apikey.infra.entity.ApiKeyDO;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyCreateReqDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyUpdateReqDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyListRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyPageRespDTO;
import com.yonagi.verse.modules.apikey.web.dto.ApiKeyRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.util.Date;
import java.util.List;

/**
 * API Key 管理服务实现
 *
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @date 2026/08/16
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApiKeyService {

    private static final String API_KEY_PREFIX = "sk_";
    private static final int API_KEY_PREFIX_LENGTH = 10;
    private static final String CREATE_API_KEY_MESSAGE = "请将此 API key 保存在安全且易于访问的地方。出于安全原因，你将无法通过 API keys 管理界面再次查看它。如果你丟失了这个 key，将需要重新创建。";
    private static final String CREATE_API_KEY_TIP = "提示：不要与他人共享你的 API key，或将其暴露在浏览器或其他客户端代码中。";

    private final ApiKeyMapper apiKeyMapper;
    private final TenantAccessPort tenantAccess;
    private final ApiKeyBudgetPort costBudgetService;
    private final ApiKeyListStateAssembler listStateAssembler;
    private final QueryCache queryCache;
    private final StringRedisTemplate stringRedisTemplate;

    @Transactional(rollbackFor = Exception.class)
    public void revokeClosedUsersKeys(Long userId) {
        apiKeyMapper.revokeClosedUserKeys(userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApiKeyRespDTO createApiKey(Long userId, Long tenantId, ApiKeyCreateReqDTO requestParam) {
        // 全局锁序：先锁租户行（串行化 Key 配额计数），再锁用户行，杜绝死锁与并发超限。
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForUpdate(tenantId);
        tenantAccess.requireMembership(userId, tenantId);
        if (apiKeyMapper.lockActiveKeyOwner(userId) == null) {
            throw new ClientException(com.yonagi.verse.modules.identity.api.UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }

        Date now = new Date();
        TenantPlanEntitlement entitlement = tenant.entitlement();
        if (apiKeyMapper.countActiveKeysByTenant(tenantId, now) >= entitlement.maxApiKeys()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED);
        }

        Integer rpm = normalizeLimit(requestParam.getRpm());
        Integer tpm = normalizeLimit(requestParam.getTpm());
        validateKeyRateLimits(entitlement, rpm, tpm, null, null);

        Date expiresAt = requestParam.getExpiresAt();
        if (expiresAt != null && expiresAt.before(now)) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_IS_INVALID);
        }

        String apiKey = generateApiKey();
        ApiKeyDO apiKeyDO = new ApiKeyDO();
        apiKeyDO.setApiKeyId(SnowflakeIdUtil.nextId());
        apiKeyDO.setUserId(userId);
        apiKeyDO.setTenantId(tenantId);
        // 仅存储 SHA-256 哈希，明文只在本方法内返回一次
        apiKeyDO.setApiKey(DigestUtil.sha256Hex(apiKey));
        apiKeyDO.setKeyPrefix(apiKey.substring(0, API_KEY_PREFIX_LENGTH));
        apiKeyDO.setName(requestParam.getName());
        apiKeyDO.setStatus(1);
        apiKeyDO.setExpiresAt(expiresAt);
        apiKeyDO.setRateLimitRpm(rpm);
        apiKeyDO.setRateLimitTpm(tpm);
        apiKeyDO.setCreateTime(now);
        apiKeyDO.setCostLimitEnabled(false);
        apiKeyDO.setCostConfigVersion(0L);
        ApiKeyBudgetState budgetState = ApiKeyBudgetStoreAdapter.toBudgetState(apiKeyDO);
        costBudgetService.merge(budgetState, requestParam.getCostLimit());
        ApiKeyBudgetStoreAdapter.applyBudgetState(apiKeyDO, budgetState);
        int inserted = apiKeyMapper.insert(apiKeyDO);
        if (inserted < 1) {
            log.error("Create API key failed, userId: {}, tenantId: {}", userId, tenantId);
            throw new ServerException(ApiKeyErrorCodeEnum.API_KEY_CREATE_FAILED);
        }

        ApiKeyRespDTO respDTO = new ApiKeyRespDTO();
        respDTO.setApiKeyId(apiKeyDO.getApiKeyId());
        respDTO.setName(apiKeyDO.getName());
        respDTO.setExpiresAt(apiKeyDO.getExpiresAt());
        respDTO.setApiKey(apiKey);
        respDTO.setCostLimit(ApiKeyListStateAssembler.toCostLimitConfig(apiKeyDO));
        respDTO.setCreateKeyMessage(CREATE_API_KEY_MESSAGE);
        respDTO.setCreateKeyTip(CREATE_API_KEY_TIP);
        return respDTO;
    }

    public ApiKeyPageRespDTO listApiKeys(Long userId, Long tenantId, Integer pageNum, Integer pageSize) {
        PaginationPolicy.validate(pageNum == null ? 1 : pageNum, pageSize == null ? 10 : pageSize);
        ApiKeyPageRespDTO metadata = listStateAssembler.listApiKeyMetadata(userId, tenantId, pageNum, pageSize);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return listStateAssembler.withCurrentListState(userId, tenantId, metadata);
        }
        // 高频使用时间只按当前页批量回源，并通过 QueryCache 并发许可防止缓存命中期击穿数据库。
        return queryCache.check(() -> listStateAssembler.withCurrentListState(userId, tenantId, metadata));
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean revokeApiKey(Long userId, Long tenantId, Long apiKeyId) {
        validateTenantAndMembership(userId, tenantId);
        int updated = apiKeyMapper.update(Wrappers.lambdaUpdate(ApiKeyDO.class)
                .eq(ApiKeyDO::getApiKeyId, apiKeyId)
                .eq(ApiKeyDO::getUserId, userId)
                .eq(ApiKeyDO::getTenantId, tenantId)
                .in(ApiKeyDO::getStatus, 1, 2)
                .set(ApiKeyDO::getStatus, 0));
        if (updated < 1) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_NOT_EXIST);
        }
        return Boolean.TRUE;
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean updateApiKey(Long userId, Long tenantId, Long apiKeyId, ApiKeyUpdateReqDTO requestParam) {
        // 先锁租户行以保持全局锁序（t_tenant -> t_api_key），同时串行化过期 Key 重新激活的配额校验。
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForUpdate(tenantId);
        tenantAccess.requireMembership(userId, tenantId);
        ApiKeyBudgetState apiKey = costBudgetService.lockOwnedKey(tenantId, apiKeyId, userId);
        if (!userId.equals(apiKey.getUserId())) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_NOT_EXIST);
        } else if (apiKey.getStatus() == 0) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_CAN_NOT_UPDATE);
        }
        Date oldExpiresAt = apiKey.getExpiresAt();
        Date newExpiresAt = requestParam.getExpiresAt();
        Date now = new Date();
        if (newExpiresAt != null && oldExpiresAt != null && newExpiresAt.before(oldExpiresAt)) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_BEFORE_OLD_DATE);
        } else if (newExpiresAt != null && !newExpiresAt.equals(oldExpiresAt) && newExpiresAt.before(now)) {
            throw new ClientException(ApiKeyErrorCodeEnum.API_KEY_EXPIRE_DATE_IS_INVALID);
        }

        TenantPlanEntitlement entitlement = tenant.entitlement();
        boolean wasInactive = apiKey.getStatus() == 2 || (oldExpiresAt != null && oldExpiresAt.before(now));
        boolean willBeActive = newExpiresAt == null || !newExpiresAt.before(now);
        if (wasInactive && willBeActive && apiKeyMapper.countActiveKeysByTenant(tenantId, now) >= entitlement.maxApiKeys()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_API_KEY_LIMIT_EXCEEDED);
        }

        Integer rpm = normalizeLimit(requestParam.getRpm());
        Integer tpm = normalizeLimit(requestParam.getTpm());
        validateKeyRateLimits(entitlement, rpm, tpm, apiKey.getRateLimitRpm(), apiKey.getRateLimitTpm());

        costBudgetService.merge(apiKey, requestParam.getCostLimit());
        int updated = apiKeyMapper.update(Wrappers.lambdaUpdate(ApiKeyDO.class)
                .eq(ApiKeyDO::getApiKeyId, apiKeyId)
                .eq(ApiKeyDO::getTenantId, tenantId)
                .eq(ApiKeyDO::getUserId, userId)
                .set(ApiKeyDO::getCostLimitEnabled, apiKey.getCostLimitEnabled())
                .set(ApiKeyDO::getCostLimitDailyFen, apiKey.getCostLimitDailyFen())
                .set(ApiKeyDO::getCostLimitWeeklyFen, apiKey.getCostLimitWeeklyFen())
                .set(ApiKeyDO::getCostLimitMonthlyFen, apiKey.getCostLimitMonthlyFen())
                .set(ApiKeyDO::getCostConfigVersion, apiKey.getCostConfigVersion())
                .set(ApiKeyDO::getName, requestParam.getName())
                .set(ApiKeyDO::getExpiresAt, newExpiresAt)
                .set(ApiKeyDO::getRateLimitRpm, rpm)
                .set(ApiKeyDO::getRateLimitTpm, tpm)
                .set(ApiKeyDO::getStatus, willBeActive ? 1 : 2));
        if (updated < 1) {
            log.error("Update API key failed, userId: {}, tenantId: {}, apiKeyId: {}", userId, tenantId, apiKeyId);
            throw new ServerException(ApiKeyErrorCodeEnum.API_KEY_UPDATE_ERROR);
        }
        // 失效认证缓存，使新的限流配置对后续请求立即生效
        stringRedisTemplate.delete(RedisKeyConstant.API_KEY_AUTH_KEY + apiKey.getApiKeyHash());
        return Boolean.TRUE;
    }

    public ApiKeyCostStatusRespDTO costStatus(Long userId, Long tenantId, Long keyId) {
        validateTenantAndMembership(userId, tenantId);
        return costBudgetService.status(tenantId, keyId, userId);
    }

    private void validateTenantAndMembership(Long userId, Long tenantId) {
        tenantAccess.requireMember(userId, tenantId);
    }

    /**
     * 规范化限流值：{@code null} 或非正数统一存为 {@code null}（不限），仅保留正数上限。
     */
    private Integer normalizeLimit(Integer value) {
        return value != null && value > 0 ? value : null;
    }

    /** 校验 API Key 级自定义限流不超过当前套餐硬顶（编辑时允许保留降级前未变动的旧值）。 */
    private void validateKeyRateLimits(TenantPlanEntitlement entitlement, Integer rpm, Integer tpm,
                                       Integer oldRpm, Integer oldTpm) {
        if (rpm != null && rpm > entitlement.maxRpm() && !java.util.Objects.equals(oldRpm, rpm)) {
            throw new ClientException("API Key RPM 限流不能超过当前方案上限（" + entitlement.maxRpm() + "）",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
        if (tpm != null && tpm > entitlement.maxTpm() && !java.util.Objects.equals(oldTpm, tpm)) {
            throw new ClientException("API Key TPM 限流不能超过当前方案上限（" + entitlement.maxTpm() + "）",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
    }

    private String generateApiKey() {
        byte[] randomBytes = new byte[32];
        new SecureRandom().nextBytes(randomBytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : randomBytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return API_KEY_PREFIX + sb;
    }
}
