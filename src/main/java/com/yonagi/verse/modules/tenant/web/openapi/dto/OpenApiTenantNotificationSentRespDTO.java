package com.yonagi.verse.modules.tenant.web.openapi.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OpenAPI 发送租户公告结果响应。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OpenApiTenantNotificationSentRespDTO {

    /** 是否已成功派发公告。 */
    private Boolean sent;
}
