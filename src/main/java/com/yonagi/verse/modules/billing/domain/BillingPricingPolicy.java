package com.yonagi.verse.modules.billing.domain;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;

import java.util.List;

/**
 * 租户套餐多币种权威定价策略。
 *
 * <p>人民币定价严格衍生自 {@link TenantPlanPolicy} 整数元 × 100（单位：分）；
 * 美元定价采用经批准的独立静态整数标价表（单位：美分），杜绝运行时浮动汇率与前端篡改金额。</p>
 */
public final class BillingPricingPolicy {

    private static final long MINOR_PER_MAJOR = 100L;
    private static final long STANDARD_USD_MONTHLY_CENTS = 4200L;
    private static final long STANDARD_USD_YEARLY_CENTS = 39900L;
    private static final long PREMIUM_USD_MONTHLY_CENTS = 13900L;
    private static final long PREMIUM_USD_YEARLY_CENTS = 132900L;

    private BillingPricingPolicy() {
    }

    /**
     * 解析指定套餐、计费周期与币种的应付金额（最小货币单位整数）。
     *
     * @param tier     目标付费套餐（仅允许 {@code STANDARD} / {@code PREMIUM}）
     * @param cycle    计费周期（{@code MONTHLY} / {@code YEARLY}）
     * @param currency 货币类型（{@code CNY} / {@code USD}）
     * @return 应付金额（分或美分）
     */
    public static long resolveAmountMinor(TenantPlanTier tier, BillingCycle cycle, BillingCurrency currency) {
        if (tier == null || tier == TenantPlanTier.FREE || cycle == null || currency == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        if (currency == BillingCurrency.CNY) {
            return resolveCnyMinor(tier, cycle);
        }
        return resolveUsdMinor(tier, cycle);
    }

    /** 返回指定币种下所有付费档位的标价目录，供前端收银台展示。 */
    public static List<PriceQuote> catalogForCurrency(BillingCurrency currency) {
        if (currency == null) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
        }
        return List.of(
                new PriceQuote(
                        TenantPlanTier.STANDARD,
                        currency,
                        resolveAmountMinor(TenantPlanTier.STANDARD, BillingCycle.MONTHLY, currency),
                        resolveAmountMinor(TenantPlanTier.STANDARD, BillingCycle.YEARLY, currency)),
                new PriceQuote(
                        TenantPlanTier.PREMIUM,
                        currency,
                        resolveAmountMinor(TenantPlanTier.PREMIUM, BillingCycle.MONTHLY, currency),
                        resolveAmountMinor(TenantPlanTier.PREMIUM, BillingCycle.YEARLY, currency))
        );
    }

    /** 生成标准化的订单商品标题。 */
    public static String buildOrderSubject(BillingOrderType orderType,
                                           TenantPlanTier targetPlan,
                                           BillingCycle cycle) {
        String action = orderType == BillingOrderType.RENEW ? "续费" : "升级";
        return "Verse 团队租户" + action + " - " + targetPlan.displayName() + "（" + cycle.displayName() + "）";
    }

    private static long resolveCnyMinor(TenantPlanTier tier, BillingCycle cycle) {
        for (TenantPlanPolicy.PlanCatalogEntry entry : TenantPlanPolicy.catalog()) {
            if (entry.tier() == tier) {
                long yuan = cycle == BillingCycle.YEARLY
                        ? entry.yearlyTotalPriceYuan()
                        : entry.monthlyPriceYuan();
                return Math.multiplyExact(yuan, MINOR_PER_MAJOR);
            }
        }
        throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
    }

    private static long resolveUsdMinor(TenantPlanTier tier, BillingCycle cycle) {
        if (tier == TenantPlanTier.STANDARD) {
            return cycle == BillingCycle.YEARLY ? STANDARD_USD_YEARLY_CENTS : STANDARD_USD_MONTHLY_CENTS;
        }
        if (tier == TenantPlanTier.PREMIUM) {
            return cycle == BillingCycle.YEARLY ? PREMIUM_USD_YEARLY_CENTS : PREMIUM_USD_MONTHLY_CENTS;
        }
        throw new ClientException(BillingErrorCodeEnum.BILLING_INVALID_REQUEST);
    }

    /**
     * 单币种下的付费档位价格条目。
     *
     * @param tier               套餐等级
     * @param currency           币种
     * @param monthlyAmountMinor 按月最小单位金额
     * @param yearlyAmountMinor  按年最小单位金额
     */
    public record PriceQuote(
            TenantPlanTier tier,
            BillingCurrency currency,
            long monthlyAmountMinor,
            long yearlyAmountMinor) {
    }
}
