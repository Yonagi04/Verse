package com.yonagi.verse.modules.billing.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionService;
import com.yonagi.verse.modules.billing.web.dto.BillingPortalSessionRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCancelReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingSubscriptionCurrentRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 团队租户月付自动续费订阅查询、平台解绑与 Stripe 客户门户控制器（一级业务 Scope：{@code /api/v1/billing}）。
 */
@RestController
@RequestMapping("/api/v1/billing/subscriptions")
@RequiredArgsConstructor
public class BillingSubscriptionController {

    private final BillingSubscriptionService subscriptionService;

    /** 查询当前团队租户的自动续费订阅状态及各档位首月 88 折资格（显式不缓存）。 */
    @GetMapping("/current")
    public Result<BillingSubscriptionCurrentRespDTO> getCurrentSubscription() {
        return Results.success(subscriptionService.getCurrentSubscription(UserContextHolder.get()));
    }

    /** 团队管理员在平台侧主动关闭当前自动续费订阅。 */
    @PostMapping("/cancel")
    public Result<BillingSubscriptionCurrentRespDTO> cancelSubscription(
            @Valid @RequestBody BillingSubscriptionCancelReqDTO request) {
        return Results.success(subscriptionService.cancelSubscription(UserContextHolder.get(), request));
    }

    /** 原签约本人签发 Stripe 托管 Customer Portal 一次性跳转链接。 */
    @PostMapping("/portal-session")
    public Result<BillingPortalSessionRespDTO> createPortalSession() {
        return Results.success(subscriptionService.createPortalSession(UserContextHolder.get()));
    }
}
