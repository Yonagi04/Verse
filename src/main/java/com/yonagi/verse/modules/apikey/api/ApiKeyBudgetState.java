package com.yonagi.verse.modules.apikey.api;

import lombok.Data;
import lombok.experimental.Accessors;

import java.math.BigDecimal;
import java.util.Date;

/**
 * API Key 预算状态传输对象，隔离预算域与 API Key 持久化实体 {@code ApiKeyDO}。
 */
@Data
@Accessors(chain = true)
public class ApiKeyBudgetState {

    /** 物理主键 ID。 */
    private Long id;

    /** API Key 业务 ID。 */
    private Long apiKeyId;

    /** 所属租户 ID。 */
    private Long tenantId;

    /** 创建者用户 ID。 */
    private Long userId;

    /** API Key 哈希值（仅用于失效认证缓存）。 */
    private String apiKeyHash;

    /** 状态（0=已撤销，1=正常，2=已过期）。 */
    private Integer status;

    /** 过期时间。 */
    private Date expiresAt;

    /** Key 级 RPM 限流上限。 */
    private Integer rateLimitRpm;

    /** Key 级 TPM 限流上限。 */
    private Integer rateLimitTpm;

    /** 是否启用成本限额。 */
    private Boolean costLimitEnabled;

    /** 日限额（整数分）。 */
    private BigDecimal costLimitDailyFen;

    /** 周限额（整数分）。 */
    private BigDecimal costLimitWeeklyFen;

    /** 月限额（整数分）。 */
    private BigDecimal costLimitMonthlyFen;

    /** 成本配置乐观版本号。 */
    private Long costConfigVersion;

    /** 预算数据不可用原因，空值表示数据完备。 */
    private String costDataReason;
}
