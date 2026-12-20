package com.yonagi.verse.modules.billing.web.dto;

import lombok.Data;

import java.util.List;

/**
 * 可用支付渠道与多币种套餐定价目录响应 DTO。
 */
@Data
public class BillingProvidersRespDTO {

    /** 当前是否开放线上支付下单。 */
    private Boolean enabled;

    /** 当前已启用的支付渠道列表。 */
    private List<ProviderItemDTO> providers;

    /** 按币种分组的套餐标价目录。 */
    private List<CurrencyPricingDTO> pricingCatalog;

    /** 单个支付渠道展示项 DTO。 */
    @Data
    public static class ProviderItemDTO {
        /** 支付渠道编码：ALIPAY / STRIPE。 */
        private String provider;
        /** 渠道中文展示名称。 */
        private String displayName;
        /** 该渠道计价币种：CNY / USD。 */
        private String currency;
        /** 货币展示符号：¥ / $。 */
        private String currencySymbol;
        /** 前端收银交互方式：REDIRECT_URL / QR_CODE。 */
        private String checkoutType;
        /** 该渠道当前是否开放月付自动续费签约。 */
        private Boolean autoRenewSupported;
        /** 该渠道自动续费签约模式：CHECKOUT_SUBSCRIPTION / SIGN_THEN_PAY（不支持时为空）。 */
        private String autoRenewSignMode;
    }

    /** 单个币种的各付费档位标价 DTO。 */
    @Data
    public static class CurrencyPricingDTO {
        /** 币种编码：CNY / USD。 */
        private String currency;
        /** 货币展示符号。 */
        private String currencySymbol;
        /** 付费档位价格明细列表。 */
        private List<TierPriceDTO> tiers;
    }

    /** 单个套餐档位价格明细 DTO。 */
    @Data
    public static class TierPriceDTO {
        /** 套餐等级编码：STANDARD / PREMIUM。 */
        private String tier;
        /** 按月应付金额（最小货币单位整数）。 */
        private Long monthlyAmountMinor;
        /** 按年应付金额（最小货币单位整数）。 */
        private Long yearlyAmountMinor;
        /** 按月展示金额文本（如 299.00）。 */
        private String monthlyDisplayAmount;
        /** 按年展示金额文本（如 2868.00）。 */
        private String yearlyDisplayAmount;
        /** 开启月付自动续费时的首月 88 折金额（最小货币单位整数）。 */
        private Long firstMonthAutoRenewAmountMinor;
        /** 开启月付自动续费时的首月 88 折展示金额文本（如 263.12）。 */
        private String firstMonthAutoRenewDisplayAmount;
    }
}
