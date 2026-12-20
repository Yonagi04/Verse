package com.yonagi.verse.modules.billing.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 平台侧主动关闭月付自动续费请求 DTO（携带订阅号防旧快照误操作）。
 */
@Data
public class BillingSubscriptionCancelReqDTO {

    /** 待关闭的系统唯一订阅号。 */
    @NotBlank(message = "订阅号不能为空")
    @Size(min = 8, max = 32, message = "订阅号长度非法")
    @Pattern(regexp = "[A-Za-z0-9_-]+", message = "订阅号格式非法")
    private String subscriptionNo;
}
