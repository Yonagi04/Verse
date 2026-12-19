package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;

/**
 * 支付供应商统一协议 SPI（纯配置驱动，实现类不感知运行环境）。
 *
 * <p>严格区分 {@link #isCheckoutEnabled()}（控制是否允许发起新单）与
 * {@link #isSettlementConfigured()}（控制是否可继续接收在途订单的回调、查单与补偿），
 * 保证紧急关闭新单开关时绝不丢失在途已支付订单。</p>
 */
public interface PaymentGateway {

    /** 供应商枚举类型。 */
    PaymentProviderType provider();

    /** 该渠道当前配置的计价货币。 */
    BillingCurrency currency();

    /** 前端收银台交互方式。 */
    CheckoutType checkoutType();

    /** 当前是否允许发起新的支付订单（总开关、单渠道开关及结算凭据均就绪）。 */
    boolean isCheckoutEnabled();

    /** 当前是否已配置完整验签与查单凭据（可用于在途订单回调、同步、取消与定时补偿）。 */
    boolean isSettlementConfigured();

    /** 渠道是否支持服务端主动关单（如支付宝/Stripe 为 {@code true}，PayPal Orders v2 为 {@code false}）。 */
    boolean supportsRemoteClose();

    /**
     * 渠道主动关单在买家登录/扫码前是否即可彻底作废收银台会话。
     *
     * <p>Stripe Checkout 在服务端预创建会话，作废后旧链接立即失效（{@code true}）；
     * 支付宝电脑网站支付在买家登录前尚未建单，关单返回 {@code ACQ.TRADE_NOT_EXIST} 后旧链接在到期前仍可能被支付（{@code false}）。</p>
     */
    default boolean guaranteesPreAuthRemoteClose() {
        return false;
    }

    /** 在数据库事务外向渠道创建收银台会话。 */
    GatewayCheckoutResult createCheckout(GatewayCheckoutCommand command);

    /** 校验渠道回调签名、商户归属与防重放，并解析出归一化事件；验签失败抛出 {@link WebhookVerificationException}。 */
    GatewayWebhookEvent parseAndVerifyWebhook(GatewayWebhookRequest request);

    /** 主动查询渠道侧订单最新状态。 */
    GatewayOrderQueryResult queryOrder(String orderNo, String providerSessionId, String providerTradeNo);

    /**
     * 对已授权待扣款订单执行幂等服务端 Capture（供需要两步扣款的渠道覆写）。
     *
     * @param orderNo           本地商户订单号
     * @param providerSessionId 渠道订单/会话 ID
     * @param idempotencyKey    幂等请求键
     * @return 扣款确认结果
     */
    default GatewayOrderQueryResult captureOrder(String orderNo, String providerSessionId, String idempotencyKey) {
        throw new UnsupportedOperationException("当前渠道无需服务端两步 Capture: " + provider());
    }

    /**
     * 尝试关闭渠道侧未支付订单，返回三态关单结果。
     *
     * @param orderNo           本地商户订单号
     * @param providerSessionId 渠道会话 ID
     * @return 三态关单结果（确认关闭、渠道尚未建单、或冲突失败需二次查单）
     */
    GatewayCloseOutcome closeOrder(String orderNo, String providerSessionId);

    /**
     * 向渠道发起严格幂等的原路全额退款（使用 {@code command.refundNo()} 作为幂等请求键）。
     *
     * @param command 退款命令（含不可变退款单号、渠道成交流水号与实付金额）
     * @return 归一化退款结果（网络超时或可重试系统故障抛出 {@code ServerException}）
     */
    GatewayRefundResult refundOrder(GatewayRefundCommand command);

    /**
     * 主动查询渠道侧指定退款单号的最新退款状态（用于超时重试前的先查后退核验）。
     *
     * @param command 退款查单命令
     * @return 归一化退款状态（网络超时或可重试系统故障抛出 {@code ServerException}）
     */
    GatewayRefundResult queryRefund(GatewayRefundQueryCommand command);

    /** 构造渠道约定的 Webhook 处理成功应答。 */
    GatewayWebhookAck ackSuccess();

    /** 构造渠道约定的 Webhook 处理失败应答（包含精确 HTTP 状态码）。 */
    GatewayWebhookAck ackFailure(int httpStatus, String reason);
}
