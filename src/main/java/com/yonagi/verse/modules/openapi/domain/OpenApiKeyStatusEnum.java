package com.yonagi.verse.modules.openapi.domain;

import java.time.LocalDateTime;

/**
 * OpenAPI 密钥业务展示状态枚举（由持久化状态与过期时间实时派生）。
 */
public enum OpenApiKeyStatusEnum {

    /** 有效且未过期。 */
    ACTIVE,

    /** 未吊销但已自然过期。 */
    EXPIRED,

    /** 已吊销终态。 */
    REVOKED;

    /** 持久化存储值：有效。 */
    public static final int STORED_ACTIVE = 1;

    /** 持久化存储值：已吊销。 */
    public static final int STORED_REVOKED = 0;

    /**
     * 综合持久化状态与到期时间计算当前实时展示状态。
     *
     * @param storedStatus 持久化状态（1=有效，0=已吊销）
     * @param expiresAt    到期时间（null 表示长期有效）
     * @param now          当前上海时间
     * @return 实时展示状态
     */
    public static OpenApiKeyStatusEnum resolve(Integer storedStatus, LocalDateTime expiresAt, LocalDateTime now) {
        if (!Integer.valueOf(STORED_ACTIVE).equals(storedStatus)) {
            return REVOKED;
        }
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            return EXPIRED;
        }
        return ACTIVE;
    }
}
