package com.yonagi.verse.modules.billing.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 租户套餐支付订单实体（对应 {@code t_billing_order}，不映射生成列 {@code active_tenant_id}，按 A-08 不设逻辑删除）。
 */
@Data
@TableName("t_billing_order")
public class BillingOrderDO {

    /** 自增主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 商户业务唯一订单号（对外作为渠道 out_trade_no）。 */
    private String orderNo;

    /** 所属团队租户业务 ID。 */
    private Long tenantId;

    /** 发起支付的管理员用户 ID。 */
    private Long operatorId;

    /** 客户端幂等请求标识。 */
    private String clientRequestId;

    /** 订单类型：UPGRADE / RENEW。 */
    private String orderType;

    /** 订单来源：MANUAL / AUTO_RENEW_INITIAL / AUTO_RENEW_CYCLE。 */
    private String orderSource;

    /** 关联自动续费订阅号（手工单为 NULL）。 */
    private String subscriptionNo;

    /** 关联订阅周期序号（首单=1，自动续费=2+，手工单为 NULL）。 */
    private Integer cycleSeq;

    /** 下单时租户原套餐快照。 */
    private String fromPlanTier;

    /** 目标购买套餐等级：STANDARD / PREMIUM。 */
    private String targetPlanTier;

    /** 计费周期：MONTHLY / YEARLY。 */
    private String billingCycle;

    /** 下单时租户套餐并发版本快照。 */
    private Long expectedPlanVersion;

    /** 支付供应商：ALIPAY / STRIPE。 */
    private String provider;

    /** 货币编码：CNY / USD。 */
    private String currency;

    /** 应付金额（最小货币单位整数）。 */
    private Long amountMinor;

    /** 折前原价（最小货币单位整数，历史行 NULL 等价于 amountMinor）。 */
    private Long originalAmountMinor;

    /** 命中的优惠码（如 AUTO_RENEW_FIRST_MONTH_88）。 */
    private String discountCode;

    /** 渠道实付金额（最小货币单位整数）。 */
    private Long paidAmountMinor;

    /** 订单状态机编码。 */
    private String status;

    /** 渠道预下单或收银台会话 ID。 */
    private String providerSessionId;

    /** 渠道成交流水号（空白统一存 NULL）。 */
    private String providerTradeNo;

    /** 渠道发票 ID（Stripe in_xxx，幂等防重复生单）。 */
    private String providerInvoiceId;

    /** 收银交互类型：REDIRECT_URL / QR_CODE。 */
    private String checkoutType;

    /** 收银台拉起载荷（进入终态置 NULL，日志脱敏排除）。 */
    @ToString.Exclude
    private String checkoutPayload;

    /** 订单支付截止时间（上海时间）。 */
    private LocalDateTime expiresAt;

    /** 渠道支付成功时间（上海时间）。 */
    private LocalDateTime paidAt;

    /** 租户套餐履约完成时间（上海时间）。 */
    private LocalDateTime fulfilledAt;

    /** 取消、过期或失败关单时间（上海时间）。 */
    private LocalDateTime closedAt;

    /** 失败或需人工退款原因码。 */
    private String failureCode;

    /** 补偿重试次数。 */
    private Integer retryCount;

    /** 下次允许补偿重试时间（终态置 NULL）。 */
    private LocalDateTime nextRetryAt;

    /** 乐观锁版本号。 */
    private Long version;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
