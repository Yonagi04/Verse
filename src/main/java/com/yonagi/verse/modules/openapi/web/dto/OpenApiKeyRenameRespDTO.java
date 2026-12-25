package com.yonagi.verse.modules.openapi.web.dto;

import lombok.Data;

/**
 * 重命名 OpenAPI 密钥响应数据。
 */
@Data
public class OpenApiKeyRenameRespDTO {

    /** OpenAPI Key 业务唯一标识（字符串）。 */
    private String openApiKeyId;

    /** 更新后的密钥名称。 */
    private String name;

    /** 脱敏展示掩码。 */
    private String maskedKey;

    /** 当前密钥状态。 */
    private String status;

    /** 更新时间（上海时区 ISO-8601 字符串）。 */
    private String updatedAt;
}
