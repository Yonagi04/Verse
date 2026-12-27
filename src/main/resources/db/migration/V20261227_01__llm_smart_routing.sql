-- Verse 智能模型路由（Phase 1：model=auto）表结构与事实表增量扩展（L3）
-- MySQL 8.0.12+ 末尾追加可空列均支持 ALGORITHM=INSTANT 零锁表。

CREATE TABLE IF NOT EXISTS `t_llm_route_policy` (
    `id`                         BIGINT           NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `policy_id`                  BIGINT           NOT NULL COMMENT '策略唯一业务ID（Snowflake）',
    `tenant_id`                  BIGINT           NOT NULL COMMENT '租户业务ID',
    `route_alias`                VARCHAR(32)      NOT NULL DEFAULT 'auto' COMMENT '路由别名，首期固定为 auto',
    `enabled`                    TINYINT          NOT NULL DEFAULT 1 COMMENT '是否启用智能路由：0=关闭, 1=启用',
    `default_strategy`           VARCHAR(24)      NOT NULL DEFAULT 'BALANCED' COMMENT '默认策略：BALANCED/COST_FIRST/QUALITY_FIRST/LATENCY_FIRST',
    `weight_capability`          TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义能力权重百分比(0-100)，四项须全空或全非空且和为100',
    `weight_cost`                TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义成本权重百分比(0-100)',
    `weight_latency`             TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义延迟权重百分比(0-100)',
    `weight_availability`        TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义可用性权重百分比(0-100)',
    `session_stickiness_enabled` TINYINT          NOT NULL DEFAULT 1 COMMENT '是否启用多轮会话粘性：0=否, 1=是',
    `stickiness_ttl_seconds`     INT              NOT NULL DEFAULT 1800 COMMENT '会话粘性TTL（秒，范围 60~86400）',
    `max_failover_attempts`      TINYINT UNSIGNED NOT NULL DEFAULT 3 COMMENT '单次请求最多尝试候选数（范围 1~5）',
    `unpriced_model_policy`      VARCHAR(24)      NOT NULL DEFAULT 'MEDIAN_FALLBACK' COMMENT '未定价模型处理：MEDIAN_FALLBACK/PENALIZE',
    `shadow_mode_enabled`        TINYINT          NOT NULL DEFAULT 0 COMMENT '是否开启影子模式：0=否, 1=是',
    `version`                    BIGINT           NOT NULL DEFAULT 0 COMMENT '乐观锁并发版本号',
    `updated_by`                 BIGINT           DEFAULT NULL COMMENT '最近修改人用户ID',
    `create_time`                DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`                DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_route_policy_id` (`policy_id`),
    UNIQUE KEY `uk_route_policy_tenant_alias` (`tenant_id`, `route_alias`),
    KEY `idx_route_policy_shadow` (`enabled`, `shadow_mode_enabled`, `tenant_id`),
    CONSTRAINT `ck_route_policy_weights` CHECK (
        (`weight_capability` IS NULL AND `weight_cost` IS NULL AND `weight_latency` IS NULL AND `weight_availability` IS NULL)
        OR (`weight_capability` IS NOT NULL AND `weight_cost` IS NOT NULL AND `weight_latency` IS NOT NULL AND `weight_availability` IS NOT NULL
            AND (`weight_capability` + `weight_cost` + `weight_latency` + `weight_availability`) = 100)
    ),
    CONSTRAINT `ck_route_policy_stickiness_ttl` CHECK (`stickiness_ttl_seconds` BETWEEN 60 AND 86400),
    CONSTRAINT `ck_route_policy_failover` CHECK (`max_failover_attempts` BETWEEN 1 AND 5)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户智能模型路由策略表';

CREATE TABLE IF NOT EXISTS `t_llm_service_route_profile` (
    `id`                  BIGINT           NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `tenant_id`           BIGINT           NOT NULL COMMENT '租户业务ID（与 t_llm_service.tenant_id 一致）',
    `service_id`          BIGINT           NOT NULL COMMENT 'LLM服务业务ID',
    `participate_in_auto` TINYINT          NOT NULL DEFAULT 1 COMMENT '是否参与智能路由候选池：0=不参与, 1=参与',
    `capability_tier`     TINYINT UNSIGNED DEFAULT NULL COMMENT '能力档位覆盖(1-4)，NULL=自动推断',
    `general_score`       TINYINT UNSIGNED DEFAULT NULL COMMENT '通用能力分覆盖(0-100)，NULL=自动推断',
    `reasoning_score`     TINYINT UNSIGNED DEFAULT NULL COMMENT '推理能力分覆盖(0-100)，NULL=自动推断',
    `coding_score`        TINYINT UNSIGNED DEFAULT NULL COMMENT '代码能力分覆盖(0-100)，NULL=自动推断',
    `priority_boost`      SMALLINT         NOT NULL DEFAULT 0 COMMENT '租户人工优先级偏置(-20~+20)',
    `updated_by`          BIGINT           DEFAULT NULL COMMENT '最近修改人用户ID',
    `create_time`         DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`         DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_route_profile_service` (`service_id`),
    KEY `idx_route_profile_tenant_service` (`tenant_id`, `service_id`),
    CONSTRAINT `ck_route_profile_tier` CHECK (`capability_tier` IS NULL OR `capability_tier` BETWEEN 1 AND 4),
    CONSTRAINT `ck_route_profile_scores` CHECK (
        (`general_score` IS NULL OR `general_score` <= 100)
        AND (`reasoning_score` IS NULL OR `reasoning_score` <= 100)
        AND (`coding_score` IS NULL OR `coding_score` <= 100)
    ),
    CONSTRAINT `ck_route_profile_boost` CHECK (`priority_boost` BETWEEN -20 AND 20)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM模型智能路由能力画像覆盖表';

ALTER TABLE `t_token_usage`
    ADD COLUMN `requested_model` VARCHAR(100) DEFAULT NULL COMMENT '原始请求模型别名（如 auto；固定调用为空）',
    ADD COLUMN `route_strategy`  VARCHAR(24)  DEFAULT NULL COMMENT '智能路由生效策略（非路由调用为空）';

ALTER TABLE `t_llm_audit_log`
    ADD COLUMN `requested_model`  VARCHAR(100) DEFAULT NULL COMMENT '原始请求模型别名',
    ADD COLUMN `route_strategy`   VARCHAR(24)  DEFAULT NULL COMMENT '智能路由生效策略',
    ADD COLUMN `route_complexity` VARCHAR(24)  DEFAULT NULL COMMENT '智能路由判定复杂度档位',
    ADD COLUMN `route_latency_ms` INT          DEFAULT NULL COMMENT '智能路由决策耗时（毫秒）';
