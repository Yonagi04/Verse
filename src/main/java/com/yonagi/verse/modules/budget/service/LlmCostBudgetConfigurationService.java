package com.yonagi.verse.modules.budget.service;
import com.yonagi.verse.modules.budget.infra.entity.LlmCostBudgetDO;
import com.yonagi.verse.modules.budget.infra.mapper.LlmCostBudgetMapper;
import com.yonagi.verse.modules.budget.web.dto.LlmCostBudgetUpdateReqDTO;
import com.yonagi.verse.modules.budget.web.dto.LlmCostStatusRespDTO;
import com.yonagi.verse.modules.apikey.api.CostBudgetErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.CostWarningPatch;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.apikey.api.CostLimitPatch;
import com.yonagi.verse.common.util.BudgetPeriodResolver;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.*;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.llm.api.ModelBudgetConfigPort;
import com.yonagi.verse.modules.llm.api.PricingConfigurationPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.util.*;

/** 管理权限、最终价格和预算配置在同一个本地事务校验。所有读取不缓存。 */
@Service @RequiredArgsConstructor
public class LlmCostBudgetConfigurationService implements ModelBudgetConfigPort {
    private final LlmCostBudgetMapper budgets;
    private final LlmModelReadPort services;
    private final PricingConfigurationPort pricing;
    private final TenantAccessPort access;
    private final LlmCostBudgetLedger ledger;
    private final BudgetPeriodResolver time;
    private final UserDirectoryPort users;

    public String requireMember(Long tenantId, Long userId) {
        // 先以租户共享锁协调两种历史成员写锁序，避免多表 JOIN 的锁序由执行计划决定。
        access.lockActiveTenantForShare(tenantId);
        if (users.lockActiveUserForShare(userId).isEmpty())
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        String role = budgets.role(tenantId, userId);
        if (!List.of("MEMBER", "ADMIN", "SUPER_ADMIN").contains(role == null ? "" : role))
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        return role;
    }
    public void requireAdmin(Long tenantId, Long userId) {
        if (!isAdmin(requireMember(tenantId, userId))) throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
    }
    private boolean isAdmin(String role) { return "ADMIN".equals(role) || "SUPER_ADMIN".equals(role); }

    /** 新模型无历史，只在创建模型的事务内初始化 READY。 */
    @Override
    public void create(Long userId, Long tenantId, Long serviceId, CostLimitPatch limit, CostWarningPatch warning, PricingConfigReqDTO price) {
        requireAdmin(tenantId, userId);
        LlmCostBudgetDO row = new LlmCostBudgetDO(); row.setId(SnowflakeIdUtil.nextId());
        row.setTenantId(tenantId); row.setServiceId(serviceId); row.setCostLimitEnabled(false);
        row.setWarningEnabled(false); row.setWarningThresholdPercent(80); row.setWarningChannels("[]"); row.setConfigVersion(0L);
        row.setCreateTime(time.local(time.now())); row.setUpdateTime(row.getCreateTime());
        merge(row, limit, warning, price, tenantId, serviceId, true); budgets.insert(row);
    }
    /** 调用方已锁模型元数据；此方法不使用 REQUIRES_NEW，价格保存失败整次回滚。 */
    @Override
    public void mergeForEdit(Long userId, Long tenantId, Long serviceId, CostLimitPatch limit, CostWarningPatch warning, PricingConfigReqDTO price) {
        requireAdmin(tenantId, userId);
        if (limit == null && warning == null && price == null) return;
        LlmCostBudgetDO row = ledger.lock(tenantId, serviceId);
        merge(row, limit, warning, price, tenantId, serviceId, false);
        save(row);
        ledger.capture(row);
    }
    private void merge(LlmCostBudgetDO row, CostLimitPatch patch, CostWarningPatch warning, PricingConfigReqDTO price,
            Long tenantId, Long serviceId, boolean creating) {
        if (!creating && (patch != null || warning != null)) {
            if (patch == null || patch.getExpectedVersion() == null) throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
            if (!String.valueOf(row.getConfigVersion()).equals(patch.getExpectedVersion())) throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
        }
        String previous = JSON.toJSONString(List.of(LlmCostBudgetLedger.config(row), Boolean.TRUE.equals(row.getWarningEnabled()),
                row.getWarningThresholdPercent(), LlmCostBudgetLedger.channels(row)));
        boolean oldWarningEnabled = Boolean.TRUE.equals(row.getWarningEnabled());
        List<String> oldChannels = LlmCostBudgetLedger.channels(row);
        if (patch != null) {
            if (patch.getEnabled() != null) row.setCostLimitEnabled(patch.getEnabled());
            if (patch.isDailyPresent()) row.setDailyLimitFen(decimal(patch.getDailyLimitFen()));
            if (patch.isWeeklyPresent()) row.setWeeklyLimitFen(decimal(patch.getWeeklyLimitFen()));
            if (patch.isMonthlyPresent()) row.setMonthlyLimitFen(decimal(patch.getMonthlyLimitFen()));
        }
        if (warning != null) {
            if (warning.getEnabled() != null) row.setWarningEnabled(warning.getEnabled());
            if (warning.getThresholdPercent() != null) row.setWarningThresholdPercent(warning.getThresholdPercent());
            if (warning.getChannels() != null) row.setWarningChannels(JSON.toJSONString(warning.getChannels()));
        }
        validateWarningPlanDelta(tenantId, oldWarningEnabled, oldChannels,
                Boolean.TRUE.equals(row.getWarningEnabled()), LlmCostBudgetLedger.channels(row));
        boolean enabled = Boolean.TRUE.equals(row.getCostLimitEnabled());
        if (enabled && price != null && Boolean.FALSE.equals(price.getEnabled()))
            throw new ClientException(CostBudgetErrorCodeEnum.LLM_PRICE_DISABLE_REQUIRES_BUDGET_OFF);
        boolean eligible = price == null ? pricing.eligible(tenantId, serviceId) : Boolean.TRUE.equals(price.getEnabled());
        if (eligible && price != null) pricing.validate(price);
        if (enabled) {
            if (!eligible) throw new ClientException(CostBudgetErrorCodeEnum.LLM_PRICE_REQUIRED);
            if (row.getDailyLimitFen() == null && row.getWeeklyLimitFen() == null && row.getMonthlyLimitFen() == null)
                throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
            // 关闭预警不依赖费用恢复；金额变更/启用仍要求完整数据。
            boolean onlyWarningOff = patch != null && patch.getEnabled() == null && !patch.isDailyPresent()
                    && !patch.isWeeklyPresent() && !patch.isMonthlyPresent() && warning != null
                    && Boolean.FALSE.equals(warning.getEnabled()) && price == null;
            if (!onlyWarningOff && !ledger.ready(row, time.now())) throw new ClientException(CostBudgetErrorCodeEnum.NOT_READY);
        }
        boolean explicitWarningOn = warning != null && Boolean.TRUE.equals(warning.getEnabled());
        if ((explicitWarningOn || enabled && Boolean.TRUE.equals(row.getWarningEnabled()))
                && (!enabled || !eligible || LlmCostBudgetLedger.channels(row).isEmpty()))
            throw new ClientException(CostBudgetErrorCodeEnum.WARNING_INVALID);
        String next = JSON.toJSONString(List.of(LlmCostBudgetLedger.config(row), Boolean.TRUE.equals(row.getWarningEnabled()),
                row.getWarningThresholdPercent(), LlmCostBudgetLedger.channels(row)));
        if (!previous.equals(next) || price != null && !creating) row.setConfigVersion(Math.addExact(row.getConfigVersion(), 1));
        row.setUpdateTime(time.local(time.now()));
    }
    private void save(LlmCostBudgetDO row) {
        // updateById 会省略 null；清空某周期必须明确写 null。
        budgets.update(Wrappers.lambdaUpdate(LlmCostBudgetDO.class).eq(LlmCostBudgetDO::getId, row.getId())
                .set(LlmCostBudgetDO::getCostLimitEnabled, row.getCostLimitEnabled())
                .set(LlmCostBudgetDO::getDailyLimitFen, row.getDailyLimitFen()).set(LlmCostBudgetDO::getWeeklyLimitFen, row.getWeeklyLimitFen())
                .set(LlmCostBudgetDO::getMonthlyLimitFen, row.getMonthlyLimitFen()).set(LlmCostBudgetDO::getWarningEnabled, row.getWarningEnabled())
                .set(LlmCostBudgetDO::getWarningThresholdPercent, row.getWarningThresholdPercent()).set(LlmCostBudgetDO::getWarningChannels, row.getWarningChannels())
                .set(LlmCostBudgetDO::getConfigVersion, row.getConfigVersion()).set(LlmCostBudgetDO::getUpdateTime, row.getUpdateTime()));
    }
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public LlmCostStatusRespDTO update(Long userId, Long tenantId, Long serviceId, LlmCostBudgetUpdateReqDTO patch) {
        requireAdmin(tenantId, userId);
        lockService(tenantId, serviceId);
        if (patch.getCostLimit() == null && patch.getCostWarning() == null) throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        mergeForEdit(userId, tenantId, serviceId, patch.getCostLimit(), patch.getCostWarning(), null);
        return view(tenantId, serviceId, true);
    }

    /**
     * 供 OpenAPI 使用的模型成本预算局部更新（PATCH 语义）：
     * 使用独立顶层 {@code expectedVersion}（支持仅更新预警），在副本上完成校验并支持同值幂等重交。
     */
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public LlmCostStatusRespDTO updateForOpenApi(Long userId,
                                                 Long tenantId,
                                                 Long serviceId,
                                                 String expectedVersion,
                                                 CostLimitPatch limit,
                                                 CostWarningPatch warning) {
        requireAdmin(tenantId, userId);
        lockService(tenantId, serviceId);
        if (limit == null && warning == null) {
            throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        }
        LlmCostBudgetDO current = ledger.lock(tenantId, serviceId);
        LlmCostBudgetDO target = copyBudget(current);
        String previous = canonicalBudgetState(current);
        boolean oldWarningEnabled = Boolean.TRUE.equals(current.getWarningEnabled());
        List<String> oldChannels = LlmCostBudgetLedger.channels(current);

        if (limit != null) {
            if (limit.getEnabled() != null) {
                target.setCostLimitEnabled(limit.getEnabled());
            }
            if (limit.isDailyPresent()) {
                target.setDailyLimitFen(decimal(limit.getDailyLimitFen()));
            }
            if (limit.isWeeklyPresent()) {
                target.setWeeklyLimitFen(decimal(limit.getWeeklyLimitFen()));
            }
            if (limit.isMonthlyPresent()) {
                target.setMonthlyLimitFen(decimal(limit.getMonthlyLimitFen()));
            }
        }
        if (warning != null) {
            if (warning.getEnabled() != null) {
                target.setWarningEnabled(warning.getEnabled());
            }
            if (warning.getThresholdPercent() != null) {
                target.setWarningThresholdPercent(warning.getThresholdPercent());
            }
            if (warning.getChannels() != null) {
                target.setWarningChannels(JSON.toJSONString(warning.getChannels()));
            }
        }

        validateWarningPlanDelta(tenantId, oldWarningEnabled, oldChannels,
                Boolean.TRUE.equals(target.getWarningEnabled()), LlmCostBudgetLedger.channels(target));

        boolean enabled = Boolean.TRUE.equals(target.getCostLimitEnabled());
        boolean eligible = pricing.eligible(tenantId, serviceId);
        if (enabled) {
            if (!eligible) {
                throw new ClientException(CostBudgetErrorCodeEnum.LLM_PRICE_REQUIRED);
            }
            if (target.getDailyLimitFen() == null && target.getWeeklyLimitFen() == null && target.getMonthlyLimitFen() == null) {
                throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
            }
            boolean onlyWarningOff = (limit == null || (limit.getEnabled() == null
                    && !limit.isDailyPresent() && !limit.isWeeklyPresent() && !limit.isMonthlyPresent()))
                    && warning != null && Boolean.FALSE.equals(warning.getEnabled());
            if (!onlyWarningOff && !ledger.ready(target, time.now())) {
                throw new ClientException(CostBudgetErrorCodeEnum.NOT_READY);
            }
        }
        boolean explicitWarningOn = warning != null && Boolean.TRUE.equals(warning.getEnabled());
        if ((explicitWarningOn || (enabled && Boolean.TRUE.equals(target.getWarningEnabled())))
                && (!enabled || !eligible || LlmCostBudgetLedger.channels(target).isEmpty())) {
            throw new ClientException(CostBudgetErrorCodeEnum.WARNING_INVALID);
        }

        String next = canonicalBudgetState(target);
        if (previous.equals(next)) {
            return view(tenantId, serviceId, true);
        }
        if (expectedVersion == null || !String.valueOf(current.getConfigVersion()).equals(expectedVersion)) {
            throw new ClientException(CostBudgetErrorCodeEnum.VERSION_CONFLICT);
        }
        target.setConfigVersion(Math.addExact(current.getConfigVersion(), 1));
        target.setUpdateTime(time.local(time.now()));
        save(target);
        ledger.capture(target);
        return view(tenantId, serviceId, true);
    }

    private LlmCostBudgetDO copyBudget(LlmCostBudgetDO row) {
        return JSON.parseObject(JSON.toJSONString(row), LlmCostBudgetDO.class);
    }

    private String canonicalBudgetState(LlmCostBudgetDO row) {
        return JSON.toJSONString(List.of(
                LlmCostBudgetLedger.config(row),
                Boolean.TRUE.equals(row.getWarningEnabled()),
                row.getWarningThresholdPercent(),
                LlmCostBudgetLedger.channels(row)));
    }
    @Override
    public void lockService(Long tenantId, Long serviceId) {
        if (!services.lockActiveService(tenantId, serviceId)) throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
    }
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public LlmCostStatusRespDTO status(Long userId, Long tenantId, Long serviceId) {
        boolean admin = isAdmin(requireMember(tenantId, userId));
        exists(tenantId, List.of(serviceId));
        return view(tenantId, serviceId, admin);
    }
    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public LlmCostStatusRespDTO.Batch statuses(Long userId, Long tenantId, List<Long> serviceIds) {
        boolean admin = isAdmin(requireMember(tenantId, userId));
        if (serviceIds == null || serviceIds.isEmpty() || serviceIds.size() > 100 || serviceIds.stream().anyMatch(Objects::isNull))
            throw new ClientException(CostBudgetErrorCodeEnum.INVALID_CONFIG);
        var ids = serviceIds.stream().distinct().sorted().toList(); exists(tenantId, ids);
        // 同一事务固定锁序；一次批量返回当前页，不逐个开启独立事务。
        return new LlmCostStatusRespDTO.Batch(ledger.snapshots(tenantId, ids,
                () -> admin ? pricing.eligibleBatch(tenantId, ids) : Set.<Long>of()).stream()
                .map(full -> visible(full, admin)).toList());
    }
    private void exists(Long tenantId, List<Long> ids) {
        long found = services.countActiveServices(tenantId, ids);
        if (found != ids.size()) throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
    }
    private LlmCostStatusRespDTO view(Long tenantId, Long serviceId, boolean admin) {
        var full = ledger.snapshot(ledger.lock(tenantId, serviceId), admin && pricing.eligible(tenantId, serviceId));
        return visible(full, admin);
    }
    private LlmCostStatusRespDTO visible(LlmCostStatusRespDTO.Full full, boolean admin) {
        if (admin) return full;
        return new LlmCostStatusRespDTO.Summary(full.serviceId(), "SUMMARY", full.budgetState(), full.retryAt(),
                full.timezone(), full.asOf(), full.limits(), "LIMITED".equals(full.budgetState())
                ? "模型调用成本已达到限额，请联系管理员或等待相关周期重置" : "UNKNOWN".equals(full.budgetState()) ? "预算校验暂不可用" : null);
    }
    /** 模型级成本硬拦截全档位开放，但外部多渠道预警按套餐权益差量门控。 */
    private void validateWarningPlanDelta(Long tenantId, boolean oldWarningEnabled, List<String> oldChannels,
                                          boolean newWarningEnabled, List<String> newChannels) {
        if (!newWarningEnabled) {
            return;
        }
        TenantSnapshot snapshot = access.requireActiveTenant(tenantId);
        if (snapshot == null) {
            return;
        }
        TenantPlanEntitlement entitlement = snapshot.entitlement();
        if (!oldWarningEnabled && !entitlement.externalAlertEnabled()) {
            throw new ClientException("当前方案不支持模型成本多渠道预警，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        for (String channel : newChannels) {
            if (!oldChannels.contains(channel) && !entitlement.isAlertChannelAllowed(channel)) {
                String required = "SMS".equals(channel) ? "尊享版" : "标准版或尊享版";
                throw new ClientException("当前方案不支持 " + channel + " 预警渠道，请升级至" + required,
                        TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
            }
        }
    }

    private BigDecimal decimal(String value) { return value == null ? null : new BigDecimal(value); }
}
