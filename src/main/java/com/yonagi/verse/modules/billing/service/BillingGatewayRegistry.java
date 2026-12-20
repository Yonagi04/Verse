package com.yonagi.verse.modules.billing.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 支付供应商适配器注册表（统一查找与能力判定）。
 */
@Component
public class BillingGatewayRegistry {

    private final Map<PaymentProviderType, PaymentGateway> gatewayMap;
    private final List<PaymentGateway> orderedGateways;

    public BillingGatewayRegistry(List<PaymentGateway> gateways) {
        Map<PaymentProviderType, PaymentGateway> map = new EnumMap<>(PaymentProviderType.class);
        List<PaymentGateway> safeList = gateways == null ? List.of()
                : gateways.stream().filter(java.util.Objects::nonNull).toList();
        for (PaymentGateway gateway : safeList) {
            if (gateway.provider() != null) {
                map.put(gateway.provider(), gateway);
            }
        }
        this.gatewayMap = Map.copyOf(map);
        this.orderedGateways = safeList;
    }

    /** 按顺序返回所有已注册渠道。 */
    public List<PaymentGateway> allGateways() {
        return orderedGateways;
    }

    /** 按顺序返回当前允许发起新单的已启用渠道。 */
    public List<PaymentGateway> checkoutEnabledGateways() {
        return orderedGateways.stream().filter(PaymentGateway::isCheckoutEnabled).toList();
    }

    /** 查找用于发起新单的支付渠道，未启用时抛出业务异常。 */
    public PaymentGateway requireCheckoutGateway(PaymentProviderType provider) {
        PaymentGateway gateway = provider == null ? null : gatewayMap.get(provider);
        if (gateway == null || !gateway.isCheckoutEnabled()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_PROVIDER_UNAVAILABLE);
        }
        return gateway;
    }

    /** 查找可用于在途订单结算、回调验签、查单或关单的支付渠道（不受停新单开关影响）。 */
    public PaymentGateway findSettlementGateway(PaymentProviderType provider) {
        PaymentGateway gateway = provider == null ? null : gatewayMap.get(provider);
        if (gateway == null || !gateway.isSettlementConfigured()) {
            return null;
        }
        return gateway;
    }

    /** 查找用于发起新月付自动续费签约的渠道，未开放自动续费时抛出业务异常。 */
    public RecurringPaymentGateway requireRecurringCheckoutGateway(PaymentProviderType provider) {
        PaymentGateway gateway = requireCheckoutGateway(provider);
        if (!(gateway instanceof RecurringPaymentGateway recurring) || !recurring.isAutoRenewEnabled()) {
            throw new ClientException(BillingErrorCodeEnum.BILLING_AUTO_RENEW_UNAVAILABLE);
        }
        return recurring;
    }

    /** 查找可用于已有订阅解约、续费重试、对账或 Portal 跳转的渠道（不受停新签开关影响）。 */
    public RecurringPaymentGateway findRecurringSettlementGateway(PaymentProviderType provider) {
        PaymentGateway gateway = findSettlementGateway(provider);
        if (gateway instanceof RecurringPaymentGateway recurring) {
            return recurring;
        }
        return null;
    }
}
