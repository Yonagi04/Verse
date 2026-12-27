-- Verse OpenAPI 开放平台用户级密钥表（L3）

CREATE TABLE IF NOT EXISTS `t_openapi_key` (
    `id`                      BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增物理主键',
    `open_api_key_id`         BIGINT       NOT NULL COMMENT 'OpenAPI Key 业务唯一ID（Snowflake）',
    `user_id`                 BIGINT       NOT NULL COMMENT '归属用户业务ID',
    `name`                    VARCHAR(64)  NOT NULL COMMENT '密钥名称（用户自定义备注）',
    `key_hash`                CHAR(64)     NOT NULL COMMENT '密钥查找摘要（SHA-256(rawKey + pepper)，绝不存明文）',
    `key_prefix`              VARCHAR(16)  NOT NULL COMMENT '密钥展示前缀（如 vok_a1b2c3，前10字符）',
    `key_suffix`              CHAR(4)      NOT NULL COMMENT '密钥展示末4位（用于脱敏辨识）',
    `expiry_policy`           VARCHAR(16)  NOT NULL COMMENT '有效期策略：ONE_MONTH/THREE_MONTHS/SIX_MONTHS/ONE_YEAR/NEVER',
    `status`                  TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：1=有效(ACTIVE), 0=已吊销(REVOKED)；自然过期由 expires_at 实时判定',
    `expires_at`              DATETIME     DEFAULT NULL COMMENT '过期时间（上海时间；NULL=长期有效）',
    `scopes_json`             VARCHAR(512) DEFAULT NULL COMMENT '二期用户批准预留：权限Scope JSON数组（首期固定NULL=跟随用户实时权限）',
    `allowed_tenant_ids_json` VARCHAR(512) DEFAULT NULL COMMENT '二期用户批准预留：允许租户ID白名单JSON数组（首期固定NULL=不限已加入租户）',
    `last_used_at`            DATETIME     DEFAULT NULL COMMENT '最近一次鉴权通过的使用时间（上海时间，异步条件回写）',
    `last_used_ip`            VARCHAR(64)  DEFAULT NULL COMMENT '最近一次鉴权通过的清洗后来源IP（<=64字符）',
    `revoked_at`              DATETIME     DEFAULT NULL COMMENT '吊销时间（上海时间；仅status=0时非空）',
    `revoke_reason`           VARCHAR(32)  DEFAULT NULL COMMENT '吊销原因：USER_REVOKED/USER_CLOSED/SECURITY_ADMIN',
    `create_time`             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（上海时间）',
    `update_time`             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '业务配置更新时间（遥测回写显式保持不变）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_open_api_key_id` (`open_api_key_id`),
    UNIQUE KEY `uk_key_hash` (`key_hash`),
    KEY `idx_user_status_expires` (`user_id`, `status`, `expires_at`),
    KEY `idx_user_create_time` (`user_id`, `create_time` DESC, `id` DESC),
    KEY `idx_status_revoked_at` (`status`, `revoked_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='OpenAPI 开放平台用户密钥表';
