package com.yonagi.verse.modules.billing.domain.gateway;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;

/**
 * 周期自动续费与协议代扣能力隔离 SPI（ISP 接口隔离，按需由支持自动续费的 {@link PaymentGateway} 实现）。
 */
public interface RecurringPaymentGateway extends PaymentGateway {

    /** 当前是否允许发起新的月付自动续费签约（含总开关、渠道自动续费开关与凭据就绪检查）。 */
    boolean isAutoRenewEnabled();

    /** 签约交互模式标识（Stripe：{@code CHECKOUT_SUBSCRIPTION}；支付宝：{@code SIGN_THEN_PAY}）。 */
    String autoRenewSignMode();

    /** 是否支持支付方托管客户门户（仅 Stripe 为 {@code true}）。 */
    default boolean supportsCustomerPortal() {
        return false;
    }

    /** 在数据库事务外向渠道创建月付自动续费首单/签约会话。 */
    GatewaySubscriptionCheckoutResult createSubscriptionCheckout(GatewaySubscriptionCheckoutCommand command);

    /** 主动查询渠道侧订阅或免密代扣协议最新状态。 */
    GatewayAgreementQueryResult queryAgreement(String subscriptionNo, String providerSubscriptionId);

    /** 服务端主动发起周期扣款（支付宝首扣/续扣，或 Stripe 失败发票 12h 重试）。 */
    GatewayRecurringChargeResult chargeRecurring(GatewayRecurringChargeCommand command);

    /** 主动查询渠道侧发票状态（Stripe 5xx 恢复与 Attempt #6 终结前在途核验用）。 */
    default GatewayInvoiceQueryResult queryInvoice(String providerInvoiceId) {
        return new GatewayInvoiceQueryResult(
                GatewayInvoiceQueryResult.InvoiceState.NOT_FOUND, providerInvoiceId, null,
                null, null, null, null, null, "UNSUPPORTED");
    }

    /** 向渠道发起幂等远程解约或取消订阅（支持期末不续与立即终止模式）。 */
    GatewayUnbindResult unbindSubscription(GatewayUnbindCommand command);

    /** 为原签约本人签发 Stripe Customer Portal 托管跳转链接（returnUrl 必须来自受信任配置）。 */
    default String createCustomerPortalUrl(String providerCustomerId, String returnUrl) {
        throw new ClientException(BillingErrorCodeEnum.BILLING_PORTAL_UNSUPPORTED);
    }
}
