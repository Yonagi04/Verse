package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户自动续费首月优惠资格核销账本实体（对应 {@code t_billing_promo_usage}，按 A-08 禁删）。
 */
@Data
@TableName("t_billing_promo_usage")
public class BillingPromoUsageDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属团队租户业务 ID。 */
    private Long tenantId;

    /** 核销套餐档位：STANDARD / PREMIUM。 */
    private String planTier;

    /** 优惠活动码（AUTO_RENEW_FIRST_MONTH_88）。 */
    private String promoCode;

    /** 核销关联的首月已履约订单号。 */
    private String orderNo;

    /** 核销关联的订阅号。 */
    private String subscriptionNo;

    /** 实际减免金额（最小货币单位整数）。 */
    private Long discountMinor;

    /** 核销时间（上海时间）。 */
    private LocalDateTime consumedAt;

    /** 创建时间。 */
    private LocalDateTime createTime;
}
