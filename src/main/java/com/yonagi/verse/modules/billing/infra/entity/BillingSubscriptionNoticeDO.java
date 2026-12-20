package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 自动续费提醒与扣款失败预警幂等投递实体（对应 {@code t_billing_subscription_notice}，终态 180 天后批删）。
 */
@Data
@TableName("t_billing_subscription_notice")
public class BillingSubscriptionNoticeDO {

    /** 自增主键（同时拼接紧凑 request_id = bn-{id}）。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 业务幂等键（唯一防重发）。 */
    private String noticeKey;

    /** 关联订阅号。 */
    private String subscriptionNo;

    /** 所属团队租户 ID。 */
    private Long tenantId;

    /** 关联订阅周期序号。 */
    private Integer cycleSeq;

    /** 关联扣款失败尝试序号（非失败预警为 0）。 */
    private Integer attemptNo;

    /** 通知类型：REMIND_7D / REMIND_3D / PAY_FAILED / SUB_UNBOUND。 */
    private String noticeType;

    /** 触达渠道：IN_APP / EMAIL / SMS。 */
    private String channel;

    /** 收件管理员 ID（IN_APP 群发为 0）。 */
    private Long recipientUserId;

    /** IN_APP 预生成雪花通知 ID（幂等键）。 */
    private Long notificationId;

    /** 外发给 Messaging 的紧凑幂等请求号（bn-{id}）。 */
    private String requestId;

    /** 展示用扣款日期文本（如 2月1日）。 */
    private String billingDateText;

    /** 展示用扣款金额文本（如 ¥299.00 / $42.00）。 */
    private String amountText;

    /** 展示用宽限期截止文本（失败预警 BUSY 退避重发渲染用）。 */
    private String graceUntilText;

    /** 脱敏扣款失败原因摘要（失败预警 BUSY 退避重发渲染用）。 */
    private String failureReasonText;

    /** 投递编排状态：PENDING / ACCEPTED / SKIPPED / FAILED。 */
    private String status;

    /** 跳过或失败原因码。 */
    private String reasonCode;

    /** 入队失败重试次数。 */
    private Integer retryCount;

    /** 下次补偿入队时间。 */
    private LocalDateTime nextRetryAt;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
