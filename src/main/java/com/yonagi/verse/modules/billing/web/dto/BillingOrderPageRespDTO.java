package com.yonagi.verse.modules.billing.web.dto;

import lombok.Data;

import java.util.List;

/**
 * 租户支付订单分页响应 DTO。
 */
@Data
public class BillingOrderPageRespDTO {

    /** 当前页码（从 1 开始）。 */
    private Integer page;

    /** 每页大小（最大 50）。 */
    private Integer size;

    /** 订单总数。 */
    private Long total;

    /** 当前页订单条目（不包含 checkoutPayload）。 */
    private List<BillingOrderDetailRespDTO> items;
}
