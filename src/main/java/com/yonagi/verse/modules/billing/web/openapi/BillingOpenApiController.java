package com.yonagi.verse.modules.billing.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.web.OpenApiPageRespDTO;
import com.yonagi.verse.modules.billing.service.BillingOrderService;
import com.yonagi.verse.modules.billing.service.BillingSubscriptionService;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import com.yonagi.verse.modules.billing.web.openapi.dto.OpenApiBillingOrderRespDTO;
import com.yonagi.verse.modules.billing.web.openapi.dto.OpenApiBillingSubscriptionRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 开放平台财务账单与自动续费订阅严格只读对账控制器（第三阶段接口 #18 ~ #21）。
 *
 * <p>仅提供只读财务对账视图，严禁暴露下单、主动同步、取消订单、取消自动续费或 Stripe Customer Portal 等资金/隐私写能力。</p>
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1")
@RequiredArgsConstructor
public class BillingOpenApiController {

    private final BillingOrderService orderService;
    private final BillingSubscriptionService subscriptionService;

    /** #18 查询当前启用的支付渠道与多币种套餐定价目录（平台全局静态目录）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BILLING_READ, tenantScope = OpenApiTenantScopeMode.GLOBAL_CATALOG)
    @GetMapping("/billing/providers")
    public Result<BillingProvidersRespDTO> listProviders() {
        return Results.success(orderService.listProviders());
    }

    /** #19 分页查询指定团队租户的历史支付订单（仅团队管理员；严格分页校验，不含收银载荷）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BILLING_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/billing/orders")
    public Result<OpenApiPageRespDTO<OpenApiBillingOrderRespDTO>> listOrders(
            @CurrentUser Long userId,
            @PathVariable Long tenantId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer size) {
        BillingOrderPageRespDTO result = orderService.listOrdersForOpenApi(userId, tenantId, page, size);
        long total = result.getTotal() == null ? 0L : result.getTotal();
        int pageSize = result.getSize() == null ? 20 : result.getSize();
        long totalPages = total == 0L ? 0L : (total + pageSize - 1L) / pageSize;
        List<OpenApiBillingOrderRespDTO> items = result.getItems() == null
                ? List.of()
                : result.getItems().stream().map(OpenApiBillingOrderRespDTO::from).toList();
        return Results.success(new OpenApiPageRespDTO<>(
                result.getPage(), pageSize, total, totalPages, items));
    }

    /** #20 只读查询指定团队租户单笔支付订单详情（仅团队管理员；裁剪收银台载荷）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BILLING_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/billing/orders/{orderNo}")
    public Result<OpenApiBillingOrderRespDTO> getOrder(@CurrentUser Long userId,
                                                       @PathVariable Long tenantId,
                                                       @PathVariable String orderNo) {
        return Results.success(OpenApiBillingOrderRespDTO.from(
                orderService.getOrderDetailForOpenApi(userId, tenantId, orderNo)));
    }

    /** #21 只读查询指定团队租户的自动续费订阅状态及首月优惠资格（仅团队管理员；裁剪交互操作字段）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.BILLING_READ, tenantScope = OpenApiTenantScopeMode.PATH_TENANT)
    @GetMapping("/tenants/{tenantId}/billing/subscription")
    public Result<OpenApiBillingSubscriptionRespDTO> getSubscription(@CurrentUser Long userId,
                                                                     @PathVariable Long tenantId) {
        return Results.success(OpenApiBillingSubscriptionRespDTO.from(
                subscriptionService.getCurrentSubscriptionForOpenApi(userId, tenantId)));
    }
}
