package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;

import cn.hutool.core.util.StrUtil;
import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.api.TenantSettingsUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantRateLimitInvalidator;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * 租户自定义设置服务实现。
 *
 * @author Yonagi
 */
@Service
@RequiredArgsConstructor
public class TenantSettingsService {

    private final TenantAccessPolicy tenantAccess;
    private final TenantMapper tenantMapper;
    private final UserTenantMapper userTenantMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final TenantRateLimitInvalidator rateLimitInvalidator;

    private final TenantActivityRecorder activityRecorder;

    @QueryCached(name = "TenantSettingsServiceImpl.getSettings", keyPrefix = TENANT_SETTINGS_KEY, seconds = HOURS_4, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant"})
    public TenantSettingsRespDTO getSettings(Long userId, Long tenantId) {
        UserTenantDO membership = requireMembership(userId, tenantId);
        TenantDO tenant = requireActiveTenant(tenantId);
        return toResponse(tenant, membership.getRole());
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public TenantSettingsRespDTO updateSettings(Long userId, Long tenantId,
                                                 TenantSettingsUpdateReqDTO requestParam) {
        TenantDO locked = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (locked == null) throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        if (userTenantMapper.lockActiveJoiningUser(userId) == null) throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        UserTenantDO membership = userTenantMapper.selectActiveMembershipForUpdate(userId, tenantId);
        if (membership == null) throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        RoleEnum role = RoleEnum.valueOf(membership.getRole());
        if (!role.isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }

        TenantDO tenant = locked;
        Integer approvalMode = requestParam.getJoinApprovalMode();
        if (approvalMode == null || (approvalMode != 0 && approvalMode != 1)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_APPROVAL_MODE_INVALID);
        }
        if ("PERSONAL".equals(tenant.getType()) && approvalMode != 0) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_APPROVAL_MODE_INVALID);
        }

        String name = StrUtil.trim(requestParam.getName());
        String description = StrUtil.trimToNull(requestParam.getDescription());
        Integer rpm = normalizeLimit(requestParam.getRateLimitRpm());
        Integer tpm = normalizeLimit(requestParam.getRateLimitTpm());
        boolean oldActivityEnabled = Integer.valueOf(1).equals(tenant.getActivityRecordingEnabled());
        boolean newActivityEnabled = requestParam.getActivityRecordingEnabled() == null
                ? oldActivityEnabled : Boolean.TRUE.equals(requestParam.getActivityRecordingEnabled());

        boolean oldPlaygroundEnabled = Integer.valueOf(1).equals(tenant.getPlaygroundEnabled());
        boolean newPlaygroundEnabled = requestParam.getPlaygroundEnabled() == null
                ? oldPlaygroundEnabled : Boolean.TRUE.equals(requestParam.getPlaygroundEnabled());

        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenant.getType(), tenant.getPlanTier());
        validatePlanDelta(tenant, entitlement, approvalMode,
                Boolean.TRUE.equals(requestParam.getAuditEnabled()), newActivityEnabled, rpm, tpm);

        java.util.List<String> changedFields = changedFields(tenant, name, description, approvalMode,
                requestParam.getAuditEnabled(), rpm, tpm, newActivityEnabled, newPlaygroundEnabled);
        if (changedFields.isEmpty()) return toResponse(tenant, membership.getRole());
        int updated = tenantMapper.update(Wrappers.lambdaUpdate(TenantDO.class)
                .eq(TenantDO::getTenantId, tenantId)
                .eq(TenantDO::getStatus, 1)
                .eq(TenantDO::getDelFlag, 0)
                .set(TenantDO::getSettingsVersion, Math.addExact(tenant.getSettingsVersion(), 1))
                .set(TenantDO::getName, name)
                .set(TenantDO::getDescription, description)
                .set(TenantDO::getJoinApprovalMode,
                        "PERSONAL".equals(tenant.getType()) ? 0 : approvalMode)
                .set(TenantDO::getAuditEnabled, Boolean.TRUE.equals(requestParam.getAuditEnabled()) ? 1 : 0)
                .set(TenantDO::getActivityRecordingEnabled, newActivityEnabled ? 1 : 0)
                .set(TenantDO::getPlaygroundEnabled, newPlaygroundEnabled ? 1 : 0)
                .set(TenantDO::getRateLimitRpm, rpm)
                .set(TenantDO::getRateLimitTpm, tpm));
        if (updated != 1) {
            throw new ServerException(TenantErrorCodeEnum.TENANT_UPDATE_ERROR);
        }

        if (!changedFields.isEmpty()) {
            TenantActivityType type = oldActivityEnabled == newActivityEnabled
                    ? TenantActivityType.TENANT_SETTINGS_UPDATED
                    : newActivityEnabled ? TenantActivityType.ACTIVITY_RECORDING_ENABLED
                    : TenantActivityType.ACTIVITY_RECORDING_DISABLED;
            TenantActivityDraft draft = TenantActivityDraft.of(type).actor(userId)
                    .target(TenantActivityTargetType.TENANT, tenantId, name)
                    .detail("changedFields", changedFields);
            if (oldActivityEnabled != newActivityEnabled) activityRecorder.recordToggle(tenantId, draft);
            else activityRecorder.record(tenantId, draft);
        }

        // 设置保存后只清租户详情缓存和 RPM 配置；当前分钟 TPM 已用量必须保留。
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        stringRedisTemplate.delete(RedisKeyConstant.TENANT_INFO_KEY + tenantId);
                        rateLimitInvalidator.invalidateTenantRpm(tenantId);
                    }
                });

        TenantDO saved = requireActiveTenant(tenantId);
        return toResponse(saved, membership.getRole());
    }

    private UserTenantDO requireMembership(Long userId, Long tenantId) {
        return tenantAccess.membership(userId, tenantId);
    }

    private TenantDO requireActiveTenant(Long tenantId) {
        return tenantAccess.activeTenant(tenantId);
    }

    private TenantSettingsRespDTO toResponse(TenantDO tenant, String role) {
        TenantPlanTier tier = TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier());
        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenant.getType(), tier);
        boolean auditConfigured = Integer.valueOf(1).equals(tenant.getAuditEnabled());
        boolean activityConfigured = Integer.valueOf(1).equals(tenant.getActivityRecordingEnabled());
        TenantSettingsRespDTO response = new TenantSettingsRespDTO();
        response.setTenantId(tenant.getTenantId());
        response.setSettingsVersion(String.valueOf(tenant.getSettingsVersion()));
        response.setType(tenant.getType());
        response.setPlanTier(tier.name());
        response.setName(tenant.getName());
        response.setDescription(tenant.getDescription());
        response.setJoinApprovalMode(tenant.getJoinApprovalMode());
        response.setAuditEnabled(auditConfigured);
        response.setEffectiveAuditEnabled(auditConfigured && entitlement.auditEnabled());
        response.setActivityRecordingEnabled(activityConfigured);
        response.setEffectiveActivityRecordingEnabled(activityConfigured && entitlement.activityRecordingEnabled());
        response.setPlaygroundEnabled(Integer.valueOf(1).equals(tenant.getPlaygroundEnabled()));
        response.setRateLimitRpm(tenant.getRateLimitRpm());
        response.setRateLimitTpm(tenant.getRateLimitTpm());
        response.setMaxRpmCap(entitlement.maxRpm());
        response.setMaxTpmCap(entitlement.maxTpm());
        response.setRole(role);
        response.setEditable(RoleEnum.valueOf(role).isAdmin());
        return response;
    }

    /** 差量软超限校验：允许保留降级前未变动的存量高配值，仅拒绝新增开启或调高受限项。 */
    private void validatePlanDelta(TenantDO old, TenantPlanEntitlement entitlement,
                                   int approvalMode, boolean newAuditEnabled,
                                   boolean newActivityEnabled, Integer rpm, Integer tpm) {
        boolean oldApprovalOn = Integer.valueOf(1).equals(old.getJoinApprovalMode());
        if (approvalMode == 1 && !oldApprovalOn && !entitlement.joinApprovalEnabled()) {
            throw new ClientException("当前方案不支持开启加入审批，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        boolean oldAuditOn = Integer.valueOf(1).equals(old.getAuditEnabled());
        if (newAuditEnabled && !oldAuditOn && !entitlement.auditEnabled()) {
            throw new ClientException("当前方案不支持开启模型调用审计，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        boolean oldActivityOn = Integer.valueOf(1).equals(old.getActivityRecordingEnabled());
        if (newActivityEnabled && !oldActivityOn && !entitlement.activityRecordingEnabled()) {
            throw new ClientException("当前方案不支持开启租户动态记录，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        if (rpm != null && rpm > entitlement.maxRpm() && !java.util.Objects.equals(old.getRateLimitRpm(), rpm)) {
            throw new ClientException("租户 RPM 限流不能超过当前方案上限（" + entitlement.maxRpm() + "），请调低或升级方案",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
        if (tpm != null && tpm > entitlement.maxTpm() && !java.util.Objects.equals(old.getRateLimitTpm(), tpm)) {
            throw new ClientException("租户 TPM 限流不能超过当前方案上限（" + entitlement.maxTpm() + "），请调低或升级方案",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
    }

    private Integer normalizeLimit(Integer value) {
        return value == null || value == 0 ? null : value;
    }

    private java.util.List<String> changedFields(TenantDO old, String name, String description,
                                                  Integer approvalMode, Boolean auditEnabled,
                                                  Integer rpm, Integer tpm, boolean activityEnabled, boolean playgroundEnabled) {
        java.util.List<String> fields = new java.util.ArrayList<>();
        if (!java.util.Objects.equals(old.getName(), name)) fields.add("name");
        if (!java.util.Objects.equals(old.getDescription(), description)) fields.add("description");
        int effectiveApproval = "PERSONAL".equals(old.getType()) ? 0 : approvalMode;
        if (!java.util.Objects.equals(old.getJoinApprovalMode(), effectiveApproval)) fields.add("joinApprovalMode");
        if (!java.util.Objects.equals(Integer.valueOf(1).equals(old.getAuditEnabled()), Boolean.TRUE.equals(auditEnabled))) fields.add("auditEnabled");
        if (!java.util.Objects.equals(old.getRateLimitRpm(), rpm)) fields.add("rateLimitRpm");
        if (!java.util.Objects.equals(old.getRateLimitTpm(), tpm)) fields.add("rateLimitTpm");
        if (Integer.valueOf(1).equals(old.getActivityRecordingEnabled()) != activityEnabled) fields.add("activityRecordingEnabled");
        if (Integer.valueOf(1).equals(old.getPlaygroundEnabled()) != playgroundEnabled) fields.add("playgroundEnabled");
        return fields;
    }
}
