package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 租户套餐月付自动续费订阅协议实体（对应 {@code t_billing_subscription}，不映射生成列 {@code active_tenant_id}，按 A-08 禁删）。
 */
@Data
@TableName("t_billing_subscription")
public class BillingSubscriptionDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 系统唯一订阅号（SUB...，对外作为渠道 external_agreement_no）。 */
    private String subscriptionNo;

    /** 所属团队租户业务 ID。 */
    private Long tenantId;

    /** 签约管理员用户 ID（用于卡片隔离与离职/注销自动解绑）。 */
    private Long subscriberUserId;

    /** 支付供应商：ALIPAY / STRIPE。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 订阅套餐等级：STANDARD / PREMIUM。 */
    private String planTier;

    /** 计费周期（当前固定 MONTHLY）。 */
    private String billingCycle;

    /** 常规月付原价（最小货币单位整数）。 */
    private Long recurringAmountMinor;

    /** 首月是否享受 88 折：0=否，1=是。 */
    private Integer firstMonthDiscounted;

    /** 订阅状态机编码。 */
    private String status;

    /** 渠道客户 ID（Stripe cus_xxx，严格按 tenant+subscriber 隔离；支付宝 open_id/user_id，日志脱敏）。 */
    @ToString.Exclude
    private String providerCustomerId;

    /** 渠道协议/订阅 ID（Stripe sub_xxx / 支付宝 agreement_no）。 */
    private String providerSubscriptionId;

    /** Stripe 当前未付 Open Invoice ID（用于 12h 重试与在途核验）。 */
    private String providerLatestInvoiceId;

    /** 锚定扣款日（Stripe 1–31；支付宝 1–28，29–31 锚定为 1）。 */
    private Integer billingAnchorDay;

    /** 当前已生效计费周期序号（首月=1，次月自动续费=2，递增）。 */
    private Integer cycleSeq;

    /** 当前计费周期开始时间（上海时间）。 */
    private LocalDateTime currentPeriodStart;

    /** 当前计费周期结束时间（上海时间）。 */
    private LocalDateTime currentPeriodEnd;

    /** 下次计划扣款时刻（ACTIVE 非空，上海时间）。 */
    private LocalDateTime nextBillingAt;

    /** 下一待发提醒阶段：T7 / T3 / NULL。 */
    private String nextNoticeStage;

    /** 下一提醒触发时刻（固定北京时间 10:00）。 */
    private LocalDateTime nextNoticeAt;

    /** PAST_DUE 3 天宽限期硬截止时刻（EXPIRED 终态保留供失败预警渲染）。 */
    private LocalDateTime graceUntil;

    /** 当前周期已执行扣款尝试次数（0..6）。 */
    private Integer renewalAttemptCount;

    /** 下次支付宝到点扣款 / 12h 失败重试 / PENDING_SIGN 对账扫描时间。 */
    private LocalDateTime nextRetryAt;

    /** 解绑/终止来源编码。 */
    private String cancelSource;

    /** 解绑/终止时间（上海时间）。 */
    private LocalDateTime canceledAt;

    /** 是否待向渠道确认远程解绑：0=否，1=是。 */
    private Integer pendingRemoteUnbind;

    /** 远程解约模式：AT_PERIOD_END / IMMEDIATE。 */
    private String remoteUnbindMode;

    /** 远程解绑已重试次数。 */
    private Integer remoteUnbindRetryCount;

    /** 下次远程解绑重试时间。 */
    private LocalDateTime remoteUnbindNextRetryAt;

    /** 渠道确认解绑完成时间。 */
    private LocalDateTime remoteUnboundAt;

    /** 首月开通关联订单号。 */
    private String initialOrderNo;

    /** 乐观锁版本号。 */
    private Long version;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
