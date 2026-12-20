package com.yonagi.verse.modules.billing.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 创建租户套餐支付订单请求 DTO（金额与币种由服务端权威决定，前端不传金额）。
 */
@Data
public class BillingOrderCreateReqDTO {

    /** 订单类型：UPGRADE（升级）或 RENEW（续费）。 */
    @NotBlank(message = "订单类型不能为空")
    @Pattern(regexp = "UPGRADE|RENEW", message = "订单类型仅支持 UPGRADE 或 RENEW")
    private String orderType;

    /** 目标付费套餐：STANDARD 或 PREMIUM。 */
    @NotBlank(message = "目标方案不能为空")
    @Pattern(regexp = "STANDARD|PREMIUM", message = "目标方案仅支持 STANDARD 或 PREMIUM")
    private String targetPlan;

    /** 计费周期：MONTHLY 或 YEARLY。 */
    @NotBlank(message = "计费周期不能为空")
    @Pattern(regexp = "MONTHLY|YEARLY", message = "计费周期仅支持 MONTHLY 或 YEARLY")
    private String billingCycle;

    /** 支付供应商编码：ALIPAY 或 STRIPE。 */
    @NotBlank(message = "支付渠道不能为空")
    @Pattern(regexp = "ALIPAY|STRIPE", message = "所选支付渠道不支持")
    private String provider;

    /** 前端观察到的租户套餐并发版本号（字符串防大数精度丢失）。 */
    @NotBlank(message = "租户方案版本号不能为空")
    @Pattern(regexp = "\\d{1,19}", message = "租户方案版本号格式非法")
    private String expectedPlanVersion;

    /** 客户端幂等请求标识（如 UUID，最长 64 字符）。 */
    @NotBlank(message = "幂等请求标识不能为空")
    @Size(min = 8, max = 64, message = "幂等请求标识长度须在 8 至 64 字符之间")
    @Pattern(regexp = "[A-Za-z0-9_-]+", message = "幂等请求标识仅允许字母、数字、下划线和连字符")
    private String clientRequestId;

    /** 是否开启按月自动续费（可选，默认 {@code false}；为 {@code true} 时仅允许 {@code MONTHLY} 周期）。 */
    private Boolean autoRenew;
}
