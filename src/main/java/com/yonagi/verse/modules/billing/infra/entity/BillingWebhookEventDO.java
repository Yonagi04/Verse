package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 支付异步回调验签事件幂等审计实体（对应 {@code t_billing_webhook_event}）。
 */
@Data
@TableName("t_billing_webhook_event")
public class BillingWebhookEventDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 支付供应商编码。 */
    private String provider;

    /** 渠道唯一事件 ID。 */
    private String providerEventId;

    /** 渠道原始事件类型。 */
    private String eventType;

    /** 关联本地商户订单号（可空）。 */
    private String orderNo;

    /** 事件携带的渠道成交流水号（可空）。 */
    private String providerTradeNo;

    /** 处理状态：RECEIVED / PROCESSED / IGNORED / FAILED。 */
    private String processStatus;

    /** 原始回调报文 SHA-256 摘要。 */
    private String payloadDigest;

    /** 脱敏后的核心业务字段摘要 JSON。 */
    private String summaryJson;

    /** 失败原因摘要（截断不超过 255 字符）。 */
    private String errorMessage;

    /** 处理完成时间。 */
    private LocalDateTime processedAt;

    /** 接收时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
