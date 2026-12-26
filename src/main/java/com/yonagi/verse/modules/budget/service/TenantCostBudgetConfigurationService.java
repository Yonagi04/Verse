package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.budget.infra.entity.TenantCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.TenantCostBudgetMapper;
import com.yonagi.verse.modules.budget.web.dto.TenantCostStatusRespDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantSettingsSaveReqDTO;
import com.yonagi.verse.modules.budget.web.dto.TenantSettingsSaveRespDTO;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.CostWarningPatch;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantSettingsPort;
import com.yonagi.verse.modules.tenant.api.TenantSettingsRespDTO;
import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import com.yonagi.verse.modules.llm.api.CostBudgetDecision;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.util.*;

/** 整份设置的事务边界，权限锁在预算锁之前；读取和确认不缓存。 */
@Service @RequiredArgsConstructor
public class TenantCostBudgetConfigurationService {
    private final TenantSettingsPort settings;
    private final TenantCostBudgetMapper budgets;
    private final TenantCostBudgetLedger ledger;
    private final TenantSettingsConfirmationService confirmation;
    private final BudgetPeriodResolver time;
    private final TenantActivityPort activities;
    public static final String WARNING = "设置成本限额后，当租户在任一配置周期内的累计预估费用达到限额，该租户所有新的模型调用（包括 PlayGround）都将被限制，直到相关周期重置或管理员调整限额。已开始的调用可能继续产生费用。确定要继续吗？";

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantCostStatusRespDTO status(Long userId, Long tenantId) {
        var tenant = settings.lockTenantForSettings(userId, tenantId, false);
        var full = ledger.snapshot(ledger.lock(tenantId), String.valueOf(tenant.settingsVersion()));
        if (RoleEnum.valueOf(tenant.memberRole()).isAdmin()) return full;
        return new TenantCostStatusRespDTO.Summary(full.tenantId(), "SUMMARY", full.budgetState(), full.retryAt(), full.timezone(),
                full.asOf(), full.limits(), "LIMITED".equals(full.budgetState()) ? "此租户调用成本已达到限额，请联系管理员或等待相关周期重置"
                : "UNKNOWN".equals(full.budgetState()) ? "预算校验暂不可用，请稍后重试" : null);
    }

    /** 供 OpenAPI 使用的租户成本水位实时查询（严格区分不存在/非成员 404、账号停用 401、管理员 Full 与成员 Summary）。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantCostStatusRespDTO statusForOpenApi(Long userId, Long tenantId) {
        TenantSettingsPort.LockedTenantSettingsOpenApi tenant = settings.lockTenantForSettingsOpenApi(userId, tenantId, false);
        TenantCostStatusRespDTO.Full full = ledger.snapshot(ledger.lock(tenantId), String.valueOf(tenant.settingsVersion()));
        if (RoleEnum.valueOf(tenant.memberRole()).isAdmin()) {
            return full;
        }
        return new TenantCostStatusRespDTO.Summary(full.tenantId(), "SUMMARY", full.budgetState(), full.retryAt(), full.timezone(),
                full.asOf(), full.limits(), "LIMITED".equals(full.budgetState()) ? "此租户调用成本已达到限额，请联系管理员或等待相关周期重置"
                : "UNKNOWN".equals(full.budgetState()) ? "预算校验暂不可用，请稍后重试" : null);
    }

    /**
     * 供 OpenAPI 使用的租户成本预算独立局部更新（PATCH + 单步显式确认语义）。
     *
     * <p>保持与整份设置相同的全局锁序（租户 -> 用户 -> 成员 -> 租户预算行），先拒绝空补丁与非法配置，
     * 支持同值幂等重交，校验顶层 {@code expectedVersion}；凡开启或变更限额金额时，校验费用就绪性并强制要求
     * {@code acknowledgeImmediateLimit = true}，提交后原子同步递增预算版本与基础设置版本并返回最新快照。</p>
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantCostStatusRespDTO.Full updateBudgetForOpenApi(Long userId,
                                                               Long tenantId,
                                                               String expectedVersion,
                                                               CostLimitPatch costLimit,
                                                               CostWarningPatch costWarning,
                                                               Boolean acknowledgeImmediateLimit) {
        if (costLimit == null && costWarning == null) {
            throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        }
        TenantSettingsPort.LockedTenantSettingsOpenApi tenant = settings.lockTenantForSettingsOpenApi(userId, tenantId, true);
        TenantCostBudgetDO current = ledger.lock(tenantId);
        TenantCostBudgetDO target = copy(current);
        merge(target, costLimit, costWarning);
        validatePlanDelta(tenant.entitlement(), current, target);

        if (costCanonical(current).equals(costCanonical(target))) {
            return ledger.snapshot(current, String.valueOf(tenant.settingsVersion()));
        }
        if (expectedVersion == null || !String.valueOf(current.getConfigVersion()).equals(expectedVersion)) {
            throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
        }
        if (needsConfirmation(current, target)) {
            CostBudgetDecision impact = ledger.preview(target);
            if (impact.unavailable()) {
                throw new ClientException(CostBudgetErrorCodeEnum.NOT_READY);
            }
            if (!Boolean.TRUE.equals(acknowledgeImmediateLimit)) {
                throw new ClientException(CostBudgetErrorCodeEnum.BUDGET_CONFIRMATION_REQUIRED);
            }
        }

        target.setConfigVersion(Math.addExact(current.getConfigVersion(), 1));
        target.setUpdateTime(time.local(time.now()));
        persist(target);
        long nextSettingsVersion = Math.addExact(tenant.settingsVersion(), 1);
        settings.bumpSettingsVersion(tenantId, tenant.settingsVersion(), nextSettingsVersion);
        activities.record(tenantId, com.yonagi.verse.modules.tenant.api.TenantActivityDraft
                .of(TenantActivityType.TENANT_SETTINGS_UPDATED)
                .actor(userId)
                .target(TenantActivityTargetType.TENANT, tenantId, tenant.tenantName())
                .detail("changedFields", List.of("costLimit", "costWarning")));
        ledger.capture(target);
        return ledger.snapshot(target, String.valueOf(nextSettingsVersion));
    }
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantSettingsSaveRespDTO save(Long userId, Long tenantId, TenantSettingsSaveReqDTO request) {
        var tenant = settings.lockTenantForSettings(userId, tenantId, true);
        var current = ledger.lock(tenantId);
        var before = snapshot(userId, tenantId, current);
        var target = copy(current);
        merge(target, request.getCostLimit(), request.getCostWarning());
        validatePlanDelta(tenant.entitlement(), current, target);
        normalize(request, tenant);
        boolean confirming = request.getConfirmationToken() != null;
        if (confirming && !explicitTarget(request)) throw new ClientException(CostBudgetErrorCodeEnum.CONFIRMATION_INVALID);
        String original = canonical(before.settings(), current), desired = canonical(request, target);
        boolean costChanged = !costCanonical(current).equals(costCanonical(target));
        boolean risk = needsConfirmation(current, target);
        var impact = risk ? ledger.preview(target) : new CostBudgetDecision(List.of(), false);
        String settingsVersion = String.valueOf(tenant.settingsVersion()), costVersion = String.valueOf(current.getConfigVersion());
        boolean proofValid = false;
        if (confirming) proofValid = confirmation.verify(request.getConfirmationToken(), userId, tenantId, settingsVersion,
                costVersion, desired, JSON.toJSONString(impact.limits()));
        // 响应丢失的原请求重交只能成为只读 no-op，不重复活动或版本。
        if (original.equals(desired)) return TenantSettingsSaveRespDTO.saved(before);
        if (!confirming) {
            if (!settingsVersion.equals(request.getSettingsVersion())) throw new ClientException(CostBudgetErrorCodeEnum.SETTINGS_VERSION_CONFLICT);
            if ((request.getCostLimit() != null || request.getCostWarning() != null) && (request.getCostLimit() == null
                    || !costVersion.equals(request.getCostLimit().getExpectedVersion()))) throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
        }
        if (risk && impact.unavailable()) throw new ClientException(CostBudgetErrorCodeEnum.NOT_READY);
        if (risk && !proofValid || confirming && !proofValid) {
            var proof = confirmation.issue(userId, tenantId, settingsVersion, costVersion, desired, JSON.toJSONString(impact.limits()));
            String warning = WARNING + (impact.limits().isEmpty() ? "" : "\n保存后将立即限制租户全部新的模型调用，预计最晚恢复：" + impact.retryAt() + "（GMT+8）。");
            return new TenantSettingsSaveRespDTO("CONFIRMATION_REQUIRED", true, warning, proof.token(), time.iso(time.local(proof.expiresAt())),
                    settingsVersion, costVersion, impact.limits(), null, confirming ? before : null);
        }
        // 先保存基础设置，旧入口同样维护版本；成本变化也只令整份设置递增一次。
        var savedSettings = settings.updateSettings(userId, tenantId, request);
        if (costChanged) {
            target.setConfigVersion(Math.addExact(current.getConfigVersion(), 1)); target.setUpdateTime(time.local(time.now()));
            persist(target);
            if (settingsVersion.equals(savedSettings.getSettingsVersion())) {
                long next = Math.addExact(tenant.settingsVersion(), 1);
                settings.bumpSettingsVersion(tenantId, tenant.settingsVersion(), next);
                savedSettings.setSettingsVersion(String.valueOf(next));
            }
            activities.record(tenantId, com.yonagi.verse.modules.tenant.api.TenantActivityDraft.of(TenantActivityType.TENANT_SETTINGS_UPDATED).actor(userId)
                    .target(TenantActivityTargetType.TENANT,tenantId,request.getName()).detail("changedFields", List.of("costLimit","costWarning")));
            ledger.capture(target);
        }
        return TenantSettingsSaveRespDTO.saved(new TenantSettingsSaveRespDTO.Snapshot(savedSettings,
                TenantCostBudgetLedger.config(target), TenantCostBudgetLedger.warning(target)));
    }
    private TenantSettingsSaveRespDTO.Snapshot snapshot(Long userId, Long tenantId, TenantCostBudgetDO row) {
        return new TenantSettingsSaveRespDTO.Snapshot(settings.getSettings(userId, tenantId), TenantCostBudgetLedger.config(row), TenantCostBudgetLedger.warning(row));
    }
    static boolean needsConfirmation(TenantCostBudgetDO old, TenantCostBudgetDO target) {
        return Boolean.TRUE.equals(target.getCostLimitEnabled()) && (!Boolean.TRUE.equals(old.getCostLimitEnabled())
                || !Objects.equals(old.getDailyLimitFen(), target.getDailyLimitFen()) || !Objects.equals(old.getWeeklyLimitFen(), target.getWeeklyLimitFen())
                || !Objects.equals(old.getMonthlyLimitFen(), target.getMonthlyLimitFen()));
    }
    private static TenantCostBudgetDO copy(TenantCostBudgetDO row) { return JSON.parseObject(JSON.toJSONString(row), TenantCostBudgetDO.class); }
    private void merge(TenantCostBudgetDO row, CostLimitPatch limit, CostWarningPatch warning) {
        if (limit != null) {
            if (limit.getEnabled() != null) row.setCostLimitEnabled(limit.getEnabled());
            if (limit.isDailyPresent()) row.setDailyLimitFen(decimal(limit.getDailyLimitFen()));
            if (limit.isWeeklyPresent()) row.setWeeklyLimitFen(decimal(limit.getWeeklyLimitFen()));
            if (limit.isMonthlyPresent()) row.setMonthlyLimitFen(decimal(limit.getMonthlyLimitFen()));
        }
        if (warning != null) {
            if (warning.getEnabled() != null) row.setWarningEnabled(warning.getEnabled());
            if (warning.getThresholdPercent() != null) row.setWarningThresholdPercent(warning.getThresholdPercent());
            if (warning.getChannels() != null) row.setWarningChannels(JSON.toJSONString(warning.getChannels()));
        }
        boolean enabled = Boolean.TRUE.equals(row.getCostLimitEnabled());
        if (enabled && row.getDailyLimitFen() == null && row.getWeeklyLimitFen() == null && row.getMonthlyLimitFen() == null)
            throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        if ((enabled && Boolean.TRUE.equals(row.getWarningEnabled()) || warning != null && Boolean.TRUE.equals(warning.getEnabled()))
                && (!enabled || TenantCostBudgetLedger.channels(row).isEmpty() || row.getWarningThresholdPercent() < 50 || row.getWarningThresholdPercent() > 99))
            throw new ClientException(CostBudgetErrorCodeEnum.WARNING_INVALID);
    }
    /** 差量软超限校验：免费版禁开租户预算，标准版仅允许月度与站内/邮件预警；允许保留未改动存量值或主动关闭。 */
    private void validatePlanDelta(TenantPlanEntitlement entitlement,
                                   TenantCostBudgetDO current,
                                   TenantCostBudgetDO target) {
        boolean oldEnabled = Boolean.TRUE.equals(current.getCostLimitEnabled());
        boolean newEnabled = Boolean.TRUE.equals(target.getCostLimitEnabled());
        boolean dailyChanged = !Objects.equals(current.getDailyLimitFen(), target.getDailyLimitFen());
        boolean weeklyChanged = !Objects.equals(current.getWeeklyLimitFen(), target.getWeeklyLimitFen());
        boolean monthlyChanged = !Objects.equals(current.getMonthlyLimitFen(), target.getMonthlyLimitFen());
        boolean oldWarning = Boolean.TRUE.equals(current.getWarningEnabled());
        boolean newWarning = Boolean.TRUE.equals(target.getWarningEnabled());
        List<String> oldChannels = TenantCostBudgetLedger.channels(current);
        List<String> newChannels = TenantCostBudgetLedger.channels(target);

        if (!entitlement.tenantCostLimitEnabled()) {
            boolean activatingOrAddingLimit = (newEnabled && !oldEnabled)
                    || (dailyChanged && target.getDailyLimitFen() != null)
                    || (weeklyChanged && target.getWeeklyLimitFen() != null)
                    || (monthlyChanged && target.getMonthlyLimitFen() != null);
            if (activatingOrAddingLimit) {
                throw new ClientException("当前方案不支持租户级成本预算拦截，请升级至标准版或尊享版",
                        TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
            }
        } else {
            if (dailyChanged && target.getDailyLimitFen() != null && !entitlement.isTenantCostPeriodAllowed("DAY")) {
                throw new ClientException("当前方案不支持租户日预算限额，请升级至尊享版",
                        TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
            }
            if (weeklyChanged && target.getWeeklyLimitFen() != null && !entitlement.isTenantCostPeriodAllowed("WEEK")) {
                throw new ClientException("当前方案不支持租户周预算限额，请升级至尊享版",
                        TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
            }
        }

        if (newWarning && !oldWarning && !entitlement.externalAlertEnabled()) {
            throw new ClientException("当前方案不支持租户成本多渠道预警，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        if (newWarning) {
            for (String channel : newChannels) {
                if (!oldChannels.contains(channel) && !entitlement.isAlertChannelAllowed(channel)) {
                    String required = "SMS".equals(channel) ? "尊享版" : "标准版或尊享版";
                    throw new ClientException("当前方案不支持 " + channel + " 预警渠道，请升级至" + required,
                            TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
                }
            }
        }
    }

    private void persist(TenantCostBudgetDO row) {
        budgets.update(Wrappers.lambdaUpdate(TenantCostBudgetDO.class).eq(TenantCostBudgetDO::getId, row.getId())
                .set(TenantCostBudgetDO::getCostLimitEnabled, row.getCostLimitEnabled()).set(TenantCostBudgetDO::getDailyLimitFen, row.getDailyLimitFen())
                .set(TenantCostBudgetDO::getWeeklyLimitFen, row.getWeeklyLimitFen()).set(TenantCostBudgetDO::getMonthlyLimitFen, row.getMonthlyLimitFen())
                .set(TenantCostBudgetDO::getWarningEnabled, row.getWarningEnabled()).set(TenantCostBudgetDO::getWarningThresholdPercent, row.getWarningThresholdPercent())
                .set(TenantCostBudgetDO::getWarningChannels, row.getWarningChannels()).set(TenantCostBudgetDO::getConfigVersion, row.getConfigVersion())
                .set(TenantCostBudgetDO::getUpdateTime, row.getUpdateTime()));
    }
    private static boolean explicitTarget(TenantSettingsSaveReqDTO r) {
        var l = r.getCostLimit(); var w = r.getCostWarning();
        return l != null && l.getEnabled() != null && l.isDailyPresent() && l.isWeeklyPresent() && l.isMonthlyPresent()
                && w != null && w.getEnabled() != null && w.getThresholdPercent() != null && w.getChannels() != null && r.getPlaygroundEnabled() != null;
    }
    private static void normalize(TenantSettingsSaveReqDTO r, TenantSettingsPort.LockedTenantSettings tenant) {
        r.setName(StrUtil.trim(r.getName())); r.setDescription(StrUtil.trimToNull(r.getDescription()));
        if ("PERSONAL".equals(tenant.type()) && !Integer.valueOf(0).equals(r.getJoinApprovalMode())) throw new ClientException(TenantErrorCodeEnum.TENANT_APPROVAL_MODE_INVALID);
        if (r.getPlaygroundEnabled() == null) r.setPlaygroundEnabled(Integer.valueOf(1).equals(tenant.playgroundEnabled()));
        if (Integer.valueOf(0).equals(r.getRateLimitRpm())) r.setRateLimitRpm(null);
        if (Integer.valueOf(0).equals(r.getRateLimitTpm())) r.setRateLimitTpm(null);
    }
    private static String canonical(TenantSettingsRespDTO r, TenantCostBudgetDO cost) {
        return canonicalValues(r.getName(), r.getDescription(), r.getJoinApprovalMode(), r.getAuditEnabled(), r.getActivityRecordingEnabled(),
                r.getPlaygroundEnabled(), r.getRateLimitRpm(), r.getRateLimitTpm(), cost);
    }
    private static String canonical(TenantSettingsSaveReqDTO r, TenantCostBudgetDO cost) {
        return canonicalValues(r.getName(), r.getDescription(), r.getJoinApprovalMode(), r.getAuditEnabled(), r.getActivityRecordingEnabled(),
                r.getPlaygroundEnabled(), r.getRateLimitRpm(), r.getRateLimitTpm(), cost);
    }
    private static String canonicalValues(String name, String description, Integer join, Boolean audit, Boolean activity, Boolean playground,
            Integer rpm, Integer tpm, TenantCostBudgetDO cost) {
        return JSON.toJSONString(Arrays.asList(name, description, join, audit, activity, playground, rpm, tpm, costCanonical(cost)));
    }
    private static String costCanonical(TenantCostBudgetDO row) {
        var c = TenantCostBudgetLedger.config(row);
        return JSON.toJSONString(Arrays.asList(c.enabled(), c.dailyLimitFen(), c.weeklyLimitFen(), c.monthlyLimitFen(),
                row.getWarningEnabled(), row.getWarningThresholdPercent(), TenantCostBudgetLedger.channels(row)));
    }
    private static BigDecimal decimal(String value) { return value == null ? null : new BigDecimal(value); }
    private static ClientException denied() { return new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED); }
}
