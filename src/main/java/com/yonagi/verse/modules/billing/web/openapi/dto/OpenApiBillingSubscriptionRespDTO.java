package com.yonagi.verse.modules.billing.web.openapi.dto;

import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import lombok.Data;

import java.util.Map;

/**
 * OpenAPI 团队自动续费订阅只读对账响应 DTO（物理裁剪 {@code canCancel} 与 {@code canOpenPortal}，
 * 全部时间字段归一化为上海时区秒级 ISO-8601）。
 */
@Data
public class OpenApiBillingSubscriptionRespDTO {

    /** 是否存在可见订阅记录。 */
    private Boolean hasSubscription;

    /** 系统唯一订阅号（无订阅时为空）。 */
    private String subscriptionNo;

    /** 订阅状态编码。 */
    private String status;

    /** 支付渠道：ALIPAY / STRIPE。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 订阅套餐等级：STANDARD / PREMIUM。 */
    private String planTier;

    /** 常规月付原价（最小货币单位整数）。 */
    private Long recurringAmountMinor;

    /** 常规月付展示金额文本。 */
    private String recurringDisplayAmount;

    /** 首月是否享受 88 折。 */
    private Boolean firstMonthDiscounted;

    /** 锚定扣款日。 */
    private Integer billingAnchorDay;

    /** 当前计费周期序号。 */
    private Integer cycleSeq;

    /** 下次自动扣款时间（上海时区秒级 ISO-8601，可空）。 */
    private String nextBillingAt;

    /** 当前计费周期结束时间（上海时区秒级 ISO-8601，可空）。 */
    private String currentPeriodEnd;

    /** 宽限期截止时间（上海时区秒级 ISO-8601，可空）。 */
    private String graceUntil;

    /** 当前周期已尝试扣款次数。 */
    private Integer renewalAttemptCount;

    /** 取消或解绑来源编码（可空）。 */
    private String cancelSource;

    /** 取消或解绑时间（上海时区秒级 ISO-8601，可空）。 */
    private String canceledAt;

    /** 原签约管理员展示名。 */
    private String subscriberDisplayName;

    /** 各套餐档位首月 88 折剩余可用资格映射。 */
    private Map<String, BillingSubscriptionCurrentRespDTO.TierDiscountEligibilityDTO> firstMonthDiscountEligibility;

    /** 从内部订阅响应显式映射，裁剪交互操作字段并归一化时间字段。 */
    public static OpenApiBillingSubscriptionRespDTO from(BillingSubscriptionCurrentRespDTO src) {
        if (src == null) {
            return null;
        }
        OpenApiBillingSubscriptionRespDTO dto = new OpenApiBillingSubscriptionRespDTO();
        dto.setHasSubscription(src.getHasSubscription());
        dto.setSubscriptionNo(src.getSubscriptionNo());
        dto.setStatus(src.getStatus());
        dto.setProvider(src.getProvider());
        dto.setCurrency(src.getCurrency());
        dto.setPlanTier(src.getPlanTier());
        dto.setRecurringAmountMinor(src.getRecurringAmountMinor());
        dto.setRecurringDisplayAmount(src.getRecurringDisplayAmount());
        dto.setFirstMonthDiscounted(src.getFirstMonthDiscounted());
        dto.setBillingAnchorDay(src.getBillingAnchorDay());
        dto.setCycleSeq(src.getCycleSeq());
        dto.setNextBillingAt(OpenApiTimestamps.normalizeIso(src.getNextBillingAt()));
        dto.setCurrentPeriodEnd(OpenApiTimestamps.normalizeIso(src.getCurrentPeriodEnd()));
        dto.setGraceUntil(OpenApiTimestamps.normalizeIso(src.getGraceUntil()));
        dto.setRenewalAttemptCount(src.getRenewalAttemptCount());
        dto.setCancelSource(src.getCancelSource());
        dto.setCanceledAt(OpenApiTimestamps.normalizeIso(src.getCanceledAt()));
        dto.setSubscriberDisplayName(src.getSubscriberDisplayName());
        dto.setFirstMonthDiscountEligibility(src.getFirstMonthDiscountEligibility());
        return dto;
    }
}
