package com.yonagi.verse.modules.openapi.infra.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * OpenAPI 开放平台用户级密钥持久化实体（对应 {@code t_openapi_key}）。
 */
@Data
@ToString(exclude = "keyHash")
@TableName("t_openapi_key")
public class OpenApiKeyDO {

    /** 自增物理主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** OpenAPI Key 业务唯一标识（Snowflake ID）。 */
    private Long openApiKeyId;

    /** 归属用户业务 ID。 */
    private Long userId;

    /** 密钥名称（用户自定义备注，1~64 字符）。 */
    private String name;

    /** 密钥查找摘要（SHA-256(rawKey + pepper)，绝不存明文）。 */
    private String keyHash;

    /** 密钥展示前缀（如 vok_a1b2c3，前 10 字符）。 */
    private String keyPrefix;

    /** 密钥展示末 4 位（用于脱敏辨识）。 */
    private String keySuffix;

    /** 创建时选定的有效期策略编码。 */
    private String expiryPolicy;

    /** 存储状态：1=有效(ACTIVE)，0=已吊销(REVOKED)；自然过期由 expiresAt 实时判定。 */
    private Integer status;

    /** 过期时间（上海时间；NULL=长期有效）。 */
    private LocalDateTime expiresAt;

    /** 二期用户批准预留：权限 Scope JSON 数组（首期固定 NULL）。 */
    private String scopesJson;

    /** 二期用户批准预留：允许租户 ID 白名单 JSON 数组（首期固定 NULL）。 */
    private String allowedTenantIdsJson;

    /** 最近一次通过鉴权的使用时间（上海时间，异步条件回写）。 */
    private LocalDateTime lastUsedAt;

    /** 最近一次通过鉴权的清洗后来源 IP（<= 64 字符）。 */
    private String lastUsedIp;

    /** 吊销时间（上海时间；仅 status=0 时非空）。 */
    private LocalDateTime revokedAt;

    /** 吊销原因编码：USER_REVOKED / USER_CLOSED / SECURITY_ADMIN。 */
    private String revokeReason;

    /** 创建时间（上海时间）。 */
    private LocalDateTime createTime;

    /** 业务配置更新时间（遥测回写显式保持不变）。 */
    private LocalDateTime updateTime;
}
