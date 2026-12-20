package com.yonagi.verse.modules.billing.web.dto;

import lombok.Data;
import lombok.ToString;

/**
 * Stripe 托管客户门户跳转会话响应 DTO。
 */
@Data
public class BillingPortalSessionRespDTO {

    /** Stripe Customer Portal 一次性受信任跳转 URL（日志脱敏排除）。 */
    @ToString.Exclude
    private String portalUrl;
}
