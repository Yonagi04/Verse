package com.yonagi.verse.modules.billing.web.dto;

import lombok.Data;

import java.util.Map;

/**
 * 当前团队租户的月付自动续费订阅状态及各档位首月 88 折资格响应 DTO。
 */
@Data
public class BillingSubscriptionCurrentRespDTO {

    /** 是否存在可见订阅记录（非 SIGN_FAILED）。 */
    private Boolean hasSubscription;

    /** 系统唯一订阅号（无订阅时为空）。 */
    private String subscriptionNo;

    /** 订阅状态：PENDING_SIGN / ACTIVE / PAST_DUE / CANCELED_AT_PERIOD_END / REPLACED / EXPIRED。 */
    private String status;

    /** 支付渠道：ALIPAY / STRIPE。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 订阅套餐等级：STANDARD / PREMIUM。 */
    private String planTier;

    /** 常规月付原价（最小货币单位整数）。 */
    private Long recurringAmountMinor;

    /** 常规月付展示金额文本（如 299.00）。 */
    private String recurringDisplayAmount;

    /** 首月是否享受 88 折。 */
    private Boolean firstMonthDiscounted;

    /** 锚定扣款日（Stripe 1–31；支付宝 1–28）。 */
    private Integer billingAnchorDay;

    /** 当前计费周期序号（首月=1，次月自动续费=2+）。 */
    private Integer cycleSeq;

    /** 下次自动扣款时间（ISO-8601 字符串，仅 ACTIVE 非空）。 */
    private String nextBillingAt;

    /** 当前计费周期结束时间（ISO-8601 字符串，可空）。 */
    private String currentPeriodEnd;

    /** 扣款失败 3 天宽限期截止时间（ISO-8601 字符串，PAST_DUE 时非空）。 */
    private String graceUntil;

    /** 当前周期已尝试扣款次数（0..6）。 */
    private Integer renewalAttemptCount;

    /** 取消或解绑来源编码（可空）。 */
    private String cancelSource;

    /** 取消或解绑时间（ISO-8601 字符串，可空）。 */
    private String canceledAt;

    /** 原签约管理员展示名（用于提示租户管理员）。 */
    private String subscriberDisplayName;

    /** 当前操作管理员是否可在平台侧关闭该订阅（任意管理员对 ACTIVE / PAST_DUE / PENDING_SIGN 为 true）。 */
    private Boolean canCancel;

    /** 当前操作管理员是否可打开 Stripe 外部客户门户（严格仅 STRIPE 且 actor.userId == subscriberUserId 为 true）。 */
    private Boolean canOpenPortal;

    /** 按套餐档位（STANDARD / PREMIUM）区分的首月 88 折剩余可用资格映射。 */
    private Map<String, TierDiscountEligibilityDTO> firstMonthDiscountEligibility;

    /** 单个套餐档位首月 88 折资格明细 DTO。 */
    @Data
    public static class TierDiscountEligibilityDTO {

        /** 该团队租户在该套餐档位是否仍享有首月 88 折资格（每租户每档位限 1 次）。 */
        private Boolean eligible;

        /** 人民币首月 88 折展示价（如 263.12）。 */
        private String cnyDiscountDisplayAmount;

        /** 美元首月 88 折展示价（如 36.96）。 */
        private String usdDiscountDisplayAmount;
    }
}
