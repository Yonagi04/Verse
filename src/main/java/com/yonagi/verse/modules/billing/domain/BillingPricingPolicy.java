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

    /** 自动续费首月 88 折活动唯一编码。 */
    public static final String PROMO_AUTO_RENEW_FIRST_MONTH_88 = "AUTO_RENEW_FIRST_MONTH_88";

    private static final long MINOR_PER_MAJOR = 100L;
    private static final long FIRST_MONTH_DISCOUNT_PERCENT = 88L;
    private static final long PERCENT_BASE = 100L;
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

    /**
     * 计算指定套餐与币种开启月付自动续费时的首月 88 折应付金额（最小货币单位整数，严禁浮点近似）。
     */
    public static long resolveFirstMonthAutoRenewMinor(TenantPlanTier tier, BillingCurrency currency) {
        long monthlyMinor = resolveAmountMinor(tier, BillingCycle.MONTHLY, currency);
        long numerator = Math.multiplyExact(monthlyMinor, FIRST_MONTH_DISCOUNT_PERCENT);
        if (numerator % PERCENT_BASE != 0L) {
            throw new IllegalStateException("月付首月 88 折金额无法整除为最小货币单位: " + monthlyMinor);
        }
        return numerator / PERCENT_BASE;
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
                        resolveAmountMinor(TenantPlanTier.STANDARD, BillingCycle.YEARLY, currency),
                        resolveFirstMonthAutoRenewMinor(TenantPlanTier.STANDARD, currency)),
                new PriceQuote(
                        TenantPlanTier.PREMIUM,
                        currency,
                        resolveAmountMinor(TenantPlanTier.PREMIUM, BillingCycle.MONTHLY, currency),
                        resolveAmountMinor(TenantPlanTier.PREMIUM, BillingCycle.YEARLY, currency),
                        resolveFirstMonthAutoRenewMinor(TenantPlanTier.PREMIUM, currency))
        );
    }

    /** 生成标准化的订单商品标题。 */
    public static String buildOrderSubject(BillingOrderType orderType,
                                           TenantPlanTier targetPlan,
                                           BillingCycle cycle) {
        String action = orderType == BillingOrderType.RENEW ? "续费" : "升级";
        return "Verse 团队租户" + action + " - " + targetPlan.displayName() + "（" + cycle.displayName() + "）";
    }

    /** 生成月付自动续费订单的商品标题（区分首月开通与周期自动扣款）。 */
    public static String buildAutoRenewOrderSubject(BillingOrderSource source,
                                                    BillingOrderType orderType,
                                                    TenantPlanTier targetPlan,
                                                    boolean discounted) {
        if (source == BillingOrderSource.AUTO_RENEW_CYCLE) {
            return "Verse 团队租户自动续费 - " + targetPlan.displayName() + "（按月）";
        }
        String action = orderType == BillingOrderType.RENEW ? "续费" : "升级";
        String suffix = discounted ? "按月自动续费·首月88折" : "按月自动续费";
        return "Verse 团队租户" + action + " - " + targetPlan.displayName() + "（" + suffix + "）";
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
     * @param tier                        套餐等级
     * @param currency                    币种
     * @param monthlyAmountMinor          按月最小单位金额
     * @param yearlyAmountMinor           按年最小单位金额
     * @param firstMonthAutoRenewMinor    按月自动续费首月 88 折最小单位金额
     */
    public record PriceQuote(
            TenantPlanTier tier,
            BillingCurrency currency,
            long monthlyAmountMinor,
            long yearlyAmountMinor,
            long firstMonthAutoRenewMinor) {

        /** 兼容既有 4 参构造。 */
        public PriceQuote(TenantPlanTier tier, BillingCurrency currency,
                          long monthlyAmountMinor, long yearlyAmountMinor) {
            this(tier, currency, monthlyAmountMinor, yearlyAmountMinor,
                    resolveFirstMonthAutoRenewMinor(tier, currency));
        }
    }
}
