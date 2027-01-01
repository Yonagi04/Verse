package com.yonagi.verse.modules.tenant.api;

import java.util.List;
import java.util.Set;

/**
 * 租户等级权益权威策略表（单一事实源）。
 *
 * <p>严格保证：{@code PERSONAL} 个人租户无论数据库原始字段为何值，均强制解析为 {@link TenantPlanTier#FREE}
 * 且成员上限锁定为 1。</p>
 */
public final class TenantPlanPolicy {

    /** 单个账号作为所有者最多同时拥有的免费版团队租户数量。 */
    public static final int MAX_OWNED_FREE_TEAM_TENANTS = 1;

    private static final String TENANT_TYPE_PERSONAL = "PERSONAL";

    private static final int BYTES_PER_MIB = 1024 * 1024;

    private static final TenantPlanEntitlement PERSONAL_FREE = new TenantPlanEntitlement(
            TenantPlanTier.FREE,
            1, 0, false, 0, 0,
            false, 0, false, false,
            5, false, 0, 0, false, false, false, false, false, 0,
            5, 60, 100_000, false,
            false, Set.of(), false, Set.of("IN_APP"),
            false, false, 0,
            7, false, false, false,
            false, 0,
            1, 3, false, 3, 60
    );

    private static final TenantPlanEntitlement TEAM_FREE = new TenantPlanEntitlement(
            TenantPlanTier.FREE,
            3, 0, false, 3, 0,
            false, 0, false, false,
            5, false, 0, 0, false, false, false, false, false, 0,
            5, 60, 100_000, false,
            false, Set.of(), false, Set.of("IN_APP"),
            false, false, 0,
            7, false, false, false,
            false, 0,
            1, 3, false, 3, 60
    );

    private static final TenantPlanEntitlement TEAM_STANDARD = new TenantPlanEntitlement(
            TenantPlanTier.STANDARD,
            25, 5, true, 10, 5,
            true, 30, true, false,
            30, true, 10 * BYTES_PER_MIB, 4 * BYTES_PER_MIB, true, false, true, false, true, 5,
            50, 600, 1_000_000, true,
            true, Set.of("MONTH"), true, Set.of("IN_APP", "EMAIL"),
            true, false, 30,
            90, true, true, false,
            true, 30,
            2, 30, true, 6, 120
    );

    private static final TenantPlanEntitlement TEAM_PREMIUM = new TenantPlanEntitlement(
            TenantPlanTier.PREMIUM,
            200, null, true, 50, 20,
            true, 365, true, true,
            200, true, 25 * BYTES_PER_MIB, 8 * BYTES_PER_MIB, true, true, true, true, true, 20,
            500, 6_000, 10_000_000, true,
            true, Set.of("DAY", "WEEK", "MONTH"), true, Set.of("IN_APP", "EMAIL", "SMS"),
            true, true, 365,
            366, true, true, true,
            true, 180,
            3, 200, true, 20, 500
    );

    private static final List<PlanCatalogEntry> CATALOG = List.of(
            new PlanCatalogEntry(
                    TenantPlanTier.FREE,
                    "免费版",
                    "面向个人开发者与 3 人内早期试用团队，零门槛跑通统一网关与基础成本防护。",
                    0, 0, 0, false, TEAM_FREE),
            new PlanCatalogEntry(
                    TenantPlanTier.STANDARD,
                    "标准版",
                    "面向成长型 AI 研发团队，解锁生产高可用、多模态转发、租户月度预算与自动对账。",
                    299, 239, 2868, true, TEAM_STANDARD),
            new PlanCatalogEntry(
                    TenantPlanTier.PREMIUM,
                    "尊享版",
                    "面向中大型企业与高频核心业务线，全链路 FinOps 闭环、SMS 强触达与合规溯源。",
                    999, 799, 9588, false, TEAM_PREMIUM)
    );

    private TenantPlanPolicy() {
    }

    /** 解析生效套餐等级（个人租户始终强制为 {@link TenantPlanTier#FREE}）。 */
    public static TenantPlanTier effectiveTier(String tenantType, TenantPlanTier rawTier) {
        if (TENANT_TYPE_PERSONAL.equals(tenantType)) {
            return TenantPlanTier.FREE;
        }
        return rawTier == null ? TenantPlanTier.FREE : rawTier;
    }

    /** 解析生效套餐等级（接受字符串枚举值）。 */
    public static TenantPlanTier effectiveTier(String tenantType, String rawTierCode) {
        return effectiveTier(tenantType, TenantPlanTier.fromCodeOrDefault(rawTierCode));
    }

    /** 根据租户类型与套餐等级解析完整不可变权益快照。 */
    public static TenantPlanEntitlement resolve(String tenantType, TenantPlanTier rawTier) {
        if (TENANT_TYPE_PERSONAL.equals(tenantType)) {
            return PERSONAL_FREE;
        }
        TenantPlanTier tier = effectiveTier(tenantType, rawTier);
        return switch (tier) {
            case FREE -> TEAM_FREE;
            case STANDARD -> TEAM_STANDARD;
            case PREMIUM -> TEAM_PREMIUM;
        };
    }

    /** 根据租户类型与字符串套餐编码解析完整不可变权益快照。 */
    public static TenantPlanEntitlement resolve(String tenantType, String rawTierCode) {
        return resolve(tenantType, TenantPlanTier.fromCodeOrDefault(rawTierCode));
    }

    /** 返回固定三档方案静态目录（供前端升级方案弹窗展示）。 */
    public static List<PlanCatalogEntry> catalog() {
        return CATALOG;
    }

    /** 三档方案静态展示条目。 */
    public record PlanCatalogEntry(
            /** 套餐等级。 */ TenantPlanTier tier,
            /** 中文名称。 */ String displayName,
            /** 方案定位说明。 */ String tagline,
            /** 按月参考单价（元/月）。 */ int monthlyPriceYuan,
            /** 按年折合月单价（元/月）。 */ int yearlyMonthlyPriceYuan,
            /** 按年参考总价（元/年）。 */ int yearlyTotalPriceYuan,
            /** 是否主推推荐档位。 */ boolean recommended,
            /** 该档位完整权益定义。 */ TenantPlanEntitlement entitlement) {
    }
}
