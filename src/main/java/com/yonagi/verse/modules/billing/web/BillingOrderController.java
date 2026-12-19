package com.yonagi.verse.modules.billing.web;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.billing.service.BillingOrderService;
import com.yonagi.verse.modules.billing.service.BillingSyncService;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderCreateReqDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderDetailRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingOrderPageRespDTO;
import com.yonagi.verse.modules.billing.web.dto.BillingProvidersRespDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 支付渠道目录、订单创建、查询、同步与取消控制器（一级业务 Scope：{@code /api/v1/billing}）。
 */
@RestController
@RequestMapping("/api/v1/billing")
@RequiredArgsConstructor
public class BillingOrderController {

    private final BillingOrderService orderService;
    private final BillingSyncService syncService;

    /** 查询当前已启用的支付渠道列表及多币种套餐定价目录。 */
    @GetMapping("/providers")
    public Result<BillingProvidersRespDTO> listProviders() {
        return Results.success(orderService.listProviders());
    }

    /** 团队管理员创建套餐升级或续费支付订单。 */
    @PostMapping("/orders/create")
    public Result<BillingOrderDetailRespDTO> createOrder(@Valid @RequestBody BillingOrderCreateReqDTO request) {
        return Results.success(orderService.createOrder(UserContextHolder.get(), request));
    }

    /** 分页查询当前团队租户的历史支付订单。 */
    @GetMapping("/orders/list")
    public Result<BillingOrderPageRespDTO> listOrders(
            @RequestParam(name = "page", required = false) Integer page,
            @RequestParam(name = "size", required = false) Integer size) {
        return Results.success(orderService.listOrders(UserContextHolder.get(), page, size));
    }

    /** 严格只读查询单笔支付订单最新状态。 */
    @GetMapping("/orders/{orderNo}/info")
    public Result<BillingOrderDetailRespDTO> getOrderInfo(@PathVariable String orderNo) {
        return Results.success(orderService.getOrderDetail(UserContextHolder.get(), orderNo));
    }

    /** 显式触发向支付渠道主动查单同步订单状态。 */
    @PostMapping("/orders/{orderNo}/sync")
    public Result<BillingOrderDetailRespDTO> syncOrder(@PathVariable String orderNo) {
        return Results.success(syncService.syncOrder(UserContextHolder.get(), orderNo));
    }

    /** 团队管理员主动取消仍处于待支付状态的订单。 */
    @PostMapping("/orders/{orderNo}/cancel")
    public Result<BillingOrderDetailRespDTO> cancelOrder(@PathVariable String orderNo) {
        return Results.success(syncService.cancelOrder(UserContextHolder.get(), orderNo));
    }
}
