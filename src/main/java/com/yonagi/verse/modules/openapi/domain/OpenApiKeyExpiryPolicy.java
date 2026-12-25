package com.yonagi.verse.modules.openapi.domain;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.openapi.api.OpenApiErrorCodeEnum;

import java.time.LocalDateTime;

/**
 * OpenAPI 密钥有效期策略枚举（由服务端按上海时区统一计算到期时间）。
 */
public enum OpenApiKeyExpiryPolicy {

    /** 有效期 1 个月。 */
    ONE_MONTH(1, 0),

    /** 有效期 3 个月（默认推荐）。 */
    THREE_MONTHS(3, 0),

    /** 有效期 6 个月。 */
    SIX_MONTHS(6, 0),

    /** 有效期 1 年。 */
    ONE_YEAR(0, 1),

    /** 长期有效（永不过期，前端强提示风险）。 */
    NEVER(0, 0);

    private final int months;
    private final int years;

    OpenApiKeyExpiryPolicy(int months, int years) {
        this.months = months;
        this.years = years;
    }

    /**
     * 按创建时间与日历语义计算到期时间；长期有效返回 {@code null}。
     *
     * @param createdAt 创建时间（上海时区）
     * @return 到期时间，长期有效为 {@code null}
     */
    public LocalDateTime calculateExpiresAt(LocalDateTime createdAt) {
        if (this == NEVER) {
            return null;
        }
        if (years > 0) {
            return createdAt.plusYears(years);
        }
        return createdAt.plusMonths(months);
    }

    /**
     * 按编码严格解析有效期策略，非法值直接抛业务异常。
     *
     * @param code 策略编码
     * @return 对应的有效期策略枚举
     */
    public static OpenApiKeyExpiryPolicy fromCode(String code) {
        if (code == null || code.isBlank()) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_EXPIRY_POLICY_INVALID);
        }
        try {
            return OpenApiKeyExpiryPolicy.valueOf(code.trim());
        } catch (IllegalArgumentException ex) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_EXPIRY_POLICY_INVALID);
        }
    }
}
