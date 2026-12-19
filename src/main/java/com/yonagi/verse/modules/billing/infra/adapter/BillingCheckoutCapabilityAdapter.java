package com.yonagi.verse.modules.billing.infra.adapter;

import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.PaymentGateway;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.tenant.api.TenantPlanCheckoutCapabilityPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 支付收银能力向 {@code tenant} 模块暴露的反向 SPI 适配器（并执行与环境无关的必填配置完整性校验）。
 */
@Component
@RequiredArgsConstructor
public class BillingCheckoutCapabilityAdapter implements TenantPlanCheckoutCapabilityPort, InitializingBean {

    private final BillingProperties properties;
    private final List<PaymentGateway> gateways;

    @Override
    public void afterPropertiesSet() {
        boolean anyCheckoutEnabled = false;
        boolean alipayCheckoutEnabled = false;
        for (PaymentGateway gateway : gateways) {
            if (gateway.isCheckoutEnabled()) {
                anyCheckoutEnabled = true;
                if (gateway.provider() == PaymentProviderType.ALIPAY) {
                    alipayCheckoutEnabled = true;
                }
            }
        }
        if (anyCheckoutEnabled) {
            BillingProperties.normalizeHttpBaseUrl(properties.getReturnBaseUrl(), "verse.billing.return-base-url");
        }
        if (alipayCheckoutEnabled) {
            BillingProperties.normalizeHttpBaseUrl(properties.getNotifyBaseUrl(), "verse.billing.notify-base-url");
        }
    }

    @Override
    public boolean isPaymentCheckoutEnabled() {
        if (!properties.isEnabled()) {
            return false;
        }
        for (PaymentGateway gateway : gateways) {
            if (gateway.isCheckoutEnabled()) {
                return true;
            }
        }
        return false;
    }
}
