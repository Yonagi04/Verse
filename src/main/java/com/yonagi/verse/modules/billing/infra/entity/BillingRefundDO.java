package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 支付异常/迟到付款自动原路退款审计实体（对应 {@code t_billing_refund}，遵循 A-08 无逻辑删除）。
 */
@Data
@TableName("t_billing_refund")
public class BillingRefundDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 系统唯一退款单号（渠道幂等键 out_request_no / Idempotency-Key）。 */
    private String refundNo;

    /** 关联商户支付订单号。 */
    private String orderNo;

    /** 所属团队租户业务 ID。 */
    private Long tenantId;

    /** 支付供应商编码：ALIPAY / STRIPE。 */
    private String provider;

    /** 目标退款的渠道成交流水号。 */
    private String targetProviderTradeNo;

    /** 渠道返回的退款流水号（可空）。 */
    private String providerRefundNo;

    /** ISO-4217 货币编码：CNY / USD。 */
    private String currency;

    /** 原路退款金额（最小货币单位整数，严格取渠道实付金额）。 */
    private Long refundAmountMinor;

    /** 触发退款原因码（如 LATE_PAID_AFTER_CLOSED）。 */
    private String reasonCode;

    /** 退款任务状态：PENDING / PROCESSING / SUCCEEDED / MANUAL_REQUIRED。 */
    private String status;

    /** 渠道拒绝或人工介入原因码。 */
    private String failureCode;

    /** 脱敏失败摘要。 */
    private String failureMessage;

    /** 自动退款尝试次数（TX-R1 抢占即递增）。 */
    private Integer retryCount;

    /** 下次允许抢占/重试时间（60s 安全租约或指数退避，终态置 NULL）。 */
    private LocalDateTime nextRetryAt;

    /** 渠道确认退款完成时间（上海时间）。 */
    private LocalDateTime refundedAt;

    /** 乐观锁版本号。 */
    private Long version;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
