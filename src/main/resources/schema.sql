-- 创建数据库
CREATE DATABASE IF NOT EXISTS verse DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE verse;

-- ============================================
-- 1. 用户表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_user` (
    `id`                    BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`               BIGINT       NOT NULL COMMENT '用户唯一标识（业务ID）',
    `username`              VARCHAR(50)  NOT NULL COMMENT '登录用户名，注册之后就不可修改，只能是字母、数字的组合',
    `nickname`              VARCHAR(50)  NOT NULL COMMENT '昵称，类似于姓名，可以修改，可以是汉字，字母，数字和符号',
    `password`              VARCHAR(255) NOT NULL COMMENT '密码（BCrypt加密）',
    `email`                 VARCHAR(256) NOT NULL COMMENT '邮箱（AES-256-GCM加密）',
    `email_hash`            VARCHAR(128)  NOT NULL COMMENT '邮箱哈希（SHA-256，用于查询）',
    `phone`                 VARCHAR(256) DEFAULT NULL COMMENT '手机号（AES-256-GCM加密）',
    `phone_hash`            VARCHAR(128)  DEFAULT NULL COMMENT '手机号哈希（SHA-256，用于查询）',
    `status`                TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0=禁用, 1=正常, 2=注销',
    `cancel_time`           DATETIME     DEFAULT NULL COMMENT '账号注销时间',
    `resource_cleanup_at`   DATETIME(3)  DEFAULT NULL COMMENT '注销关联资源清理完成时间',
    `last_active_tenant_id` BIGINT       DEFAULT NULL COMMENT '当前活跃租户ID',
    `avatar`    VARCHAR(512) DEFAULT NULL COMMENT '头像在 S3 中的 objectKey',
    `bio`       VARCHAR(255) DEFAULT NULL COMMENT '个人简介',
    `region`    VARCHAR(50)  DEFAULT NULL COMMENT '地区',
    `timezone`  VARCHAR(50)  DEFAULT NULL COMMENT '时区',
    `create_time`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `del_flag`              TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0=未删除, 1=已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_id` (`user_id`),
    UNIQUE KEY `uk_username` (`username`),
    UNIQUE KEY `uk_phone_hash` (`phone_hash`),
    KEY `idx_email_hash` (`email_hash`),
    KEY `idx_last_active_tenant_id` (`last_active_tenant_id`),
    KEY `idx_user_cleanup` (`status`,`del_flag`,`resource_cleanup_at`,`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户表';

-- ============================================
-- 2. 租户表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_tenant` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `tenant_id`   BIGINT       NOT NULL COMMENT '租户唯一标识（业务ID）',
    `settings_version` BIGINT NOT NULL DEFAULT 0 COMMENT '整份租户设置并发版本',
    `name`        VARCHAR(100) NOT NULL COMMENT '租户名称',
    `type`        VARCHAR(20)  NOT NULL COMMENT '类型：PERSONAL / TEAM',
    `plan_tier`   VARCHAR(20)  NOT NULL DEFAULT 'FREE' COMMENT '租户套餐等级：FREE / STANDARD / PREMIUM',
    `plan_version` BIGINT      NOT NULL DEFAULT 0 COMMENT '租户套餐并发版本号',
    `plan_updated_at` DATETIME DEFAULT NULL COMMENT '租户套餐最近变更时间',
    `plan_expire_at`  DATETIME DEFAULT NULL COMMENT '租户套餐到期时间（预留付费订阅）',
    `plan_grace_until` DATETIME DEFAULT NULL COMMENT '自动续费扣款失败宽限截止时间（上海时间）',
    `plan_effective_expire_at` DATETIME GENERATED ALWAYS AS (
        IF(`plan_expire_at` IS NULL, NULL,
           IF(`plan_grace_until` IS NOT NULL AND `plan_grace_until` > `plan_expire_at`,
              `plan_grace_until`, `plan_expire_at`))
    ) VIRTUAL COMMENT '有效到期截止时间（含宽限期，免费版及历史空到期行为 NULL 自动退出索引）',
    `owner_id`    BIGINT       NOT NULL COMMENT '租户所有者用户ID，团队租户随超管交接更新',
    `description` VARCHAR(255) DEFAULT NULL COMMENT '租户描述',
    `logo`        VARCHAR(512) DEFAULT NULL COMMENT '租户Logo在S3中的objectKey',
    `banner`      VARCHAR(512) DEFAULT NULL COMMENT '租户头图在S3中的objectKey',
    `status`      TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0=停用, 1=正常',
    `join_approval_mode` TINYINT NOT NULL DEFAULT 0 COMMENT '加入审批模式：0=直接加入, 1=管理员审批；TODO 2=多级审批',
    `rate_limit_rpm`   INT      DEFAULT NULL COMMENT '租户级 RPM 上限（NULL=不限）',
    `rate_limit_tpm`   INT      DEFAULT NULL COMMENT '租户级 TPM 上限（NULL=不限）',
    `audit_enabled`    TINYINT  NOT NULL DEFAULT 0 COMMENT '是否开启模型调用审计：0=关闭, 1=开启',
    `activity_recording_enabled` TINYINT NOT NULL DEFAULT 0 COMMENT '是否开启租户动态记录：0=关闭, 1=开启',
    `playground_enabled` TINYINT NOT NULL DEFAULT 0 COMMENT '是否开启 PlayGround',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `del_flag`    TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_id` (`tenant_id`),
    KEY `idx_owner_id` (`owner_id`),
    KEY `idx_owner_type_plan_status` (`owner_id`, `type`, `plan_tier`, `status`, `del_flag`),
    KEY `idx_tenant_plan_effective_expire` (`type`, `status`, `del_flag`, `plan_effective_expire_at`, `tenant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户表';

-- ============================================
-- 3. 用户-租户关联表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_user_tenant` (
    `id`               BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`          BIGINT      NOT NULL COMMENT '用户ID（业务ID）',
    `tenant_id`        BIGINT      NOT NULL COMMENT '租户ID（业务ID）',
    `role`             VARCHAR(20) NOT NULL DEFAULT 'MEMBER' COMMENT '角色：SUPER_ADMIN / ADMIN / MEMBER',
    `joined_at`        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '加入时间',
    `last_accessed_at` DATETIME    DEFAULT NULL COMMENT '最近一次切换至该租户的时间',
    `left_at`          DATETIME    DEFAULT NULL COMMENT '离开时间（NULL=仍在租户内）',
    `favorite`         TINYINT     NOT NULL DEFAULT 0 COMMENT '用户是否收藏租户：0=否, 1=是',
    `pinned`           TINYINT     NOT NULL DEFAULT 0 COMMENT '用户是否置顶租户：0=否, 1=是',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_tenant` (`user_id`, `tenant_id`),
    KEY `idx_tenant_id` (`tenant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户-租户关联表';

-- ============================================
-- 4. 租户邀请表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_tenant_invite` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `tenant_id`   BIGINT      NOT NULL COMMENT '租户ID（业务ID）',
    `code`        VARCHAR(32) NOT NULL COMMENT '邀请码（UUID前8位大写）',
    `created_by`  BIGINT      NOT NULL COMMENT '创建者用户ID',
    `expires_at`  DATETIME    DEFAULT NULL COMMENT '过期时间',
    `is_active`   TINYINT     NOT NULL DEFAULT 1 COMMENT '是否有效：0=已失效, 1=有效',
    `usage_count` INT         NOT NULL DEFAULT 0 COMMENT '通过此邀请码/链接加入的人数',
    `create_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_code` (`code`),
    KEY `idx_tenant_id` (`tenant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户邀请表';

-- ============================================
-- 5. API Key 表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_api_key` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `api_key_id`    BIGINT       NOT NULL COMMENT 'API Key唯一标识（业务ID）',
    `user_id`       BIGINT       NOT NULL COMMENT '用户ID（业务ID）',
    `tenant_id`     BIGINT       NOT NULL COMMENT '租户ID（业务ID）',
    `api_key`       VARCHAR(64)  NOT NULL COMMENT 'API Key（SHA-256哈希存储）',
    `key_prefix`    VARCHAR(16)   NOT NULL COMMENT 'API Key前缀（明文，用于识别）',
    `name`          VARCHAR(50)  DEFAULT NULL COMMENT 'Key的备注名',
    `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0=已吊销, 1=正常',
    `last_used_at`  DATETIME     DEFAULT NULL COMMENT '最近使用时间',
    `expires_at`    DATETIME     DEFAULT NULL COMMENT '过期时间（NULL=永不过期）',
    `rate_limit_rpm` INT         DEFAULT NULL COMMENT 'Key 级 RPM 上限（NULL=不限）',
    `rate_limit_tpm` INT         DEFAULT NULL COMMENT 'Key 级 TPM 上限（NULL=不限）',
    cost_limit_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '成本限制开关',
    cost_limit_daily_fen DECIMAL(20,0) NULL COMMENT '日限额，分',
    cost_limit_weekly_fen DECIMAL(20,0) NULL COMMENT '周限额，分',
    cost_limit_monthly_fen DECIMAL(20,0) NULL COMMENT '月限额，分',
    cost_config_version BIGINT NOT NULL DEFAULT 0 COMMENT '当前成本配置并发版本；变更递增，不保存历史版本行',
    cost_data_reason VARCHAR(64) NULL COMMENT '持久化费用故障原因码；NULL表示没有已知故障',
    `create_time`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_api_key` (`api_key`),
    UNIQUE KEY `uk_api_key_id` (`api_key_id`),
    KEY `idx_user_tenant` (`user_id`, `tenant_id`),
    KEY `idx_apikey_tenant_status_expires` (`tenant_id`, `status`, `expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='API Key表';

-- ============================================
-- 6. LLM 服务配置表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_llm_service` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `service_id`  BIGINT       NOT NULL COMMENT '服务唯一标识（业务ID）',
    `tenant_id`   BIGINT       NOT NULL COMMENT '租户ID（业务ID）',
    `name`        VARCHAR(50)  NOT NULL COMMENT '服务别名',
    `provider`    VARCHAR(50)  NOT NULL COMMENT '提供商（如openai, anthropic）',
    `api_url`     VARCHAR(255) DEFAULT NULL COMMENT 'API基础地址；Bedrock可为空',
    `api_key`     VARCHAR(512) DEFAULT NULL COMMENT 'AES加密的API Key；无密钥或IAM模式可为空',
    `credential_mode` VARCHAR(32) NOT NULL DEFAULT 'API_KEY' COMMENT '凭证模式',
    `provider_settings` JSON DEFAULT NULL COMMENT '经过校验的供应商协议配置',
    `model_name`  VARCHAR(100) DEFAULT NULL COMMENT '默认模型名',
    `description` VARCHAR(255) DEFAULT NULL COMMENT '模型介绍',
    `status`      TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0=禁用, 1=启用',
    `created_by`  BIGINT       NOT NULL COMMENT '创建者用户ID',
    `rate_limit_rpm` INT       DEFAULT NULL COMMENT '模型级 RPM 上限（NULL=不限）',
    `rate_limit_tpm` INT       DEFAULT NULL COMMENT '模型级 TPM 上限（NULL=不限）',
    `fallback_service_id` BIGINT DEFAULT NULL COMMENT '备用模型 serviceId（单级降级，NULL=无降级）',
    `context_window` BIGINT DEFAULT NULL COMMENT '上下文长度',
    `max_output_tokens` BIGINT DEFAULT NULL COMMENT '最大输出 Token',
    `active_pricing_id` BIGINT DEFAULT NULL COMMENT '当前计费版本业务 ID',
    `create_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `del_flag`    TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_service_id` (`service_id`),
    UNIQUE KEY `uk_tenant_name_del` (`tenant_id`, `name`, `del_flag`),
    KEY `idx_llm_created_by` (`created_by`, `id`),
    KEY `idx_tenant_id` (`tenant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM服务配置表';

CREATE TABLE IF NOT EXISTS `t_llm_service_capability` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `service_id` BIGINT NOT NULL COMMENT '模型服务业务ID',
    `operation` VARCHAR(40) NOT NULL COMMENT '客户端操作',
    `upstream_protocol` VARCHAR(40) NOT NULL COMMENT '上游协议',
    `enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '是否启用',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_service_operation` (`service_id`, `operation`),
    KEY `idx_capability_operation` (`operation`, `enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型服务能力绑定';

-- ============================================
-- 7. Token 消耗记录表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_token_usage` (
    `operation` VARCHAR(40) NOT NULL DEFAULT 'CHAT_COMPLETIONS' COMMENT '客户端操作',
    `image_count` INT DEFAULT NULL COMMENT '实际生成图片数量',
    `audio_duration_ms` BIGINT DEFAULT NULL COMMENT '实际音频时长，毫秒',
    `rerank_document_count` INT DEFAULT NULL COMMENT '实际参与重排的文档数量',
    `id`                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`           BIGINT       NOT NULL COMMENT '用户ID（业务ID）',
    `tenant_id`         BIGINT       NOT NULL COMMENT '租户ID（业务ID）',
    `api_key_id`        BIGINT       NULL COMMENT 'API Key ID；PlayGround 为空',
    `source`            VARCHAR(16)  NOT NULL DEFAULT 'API_KEY' COMMENT 'API_KEY/PLAYGROUND',
    `service_id`        BIGINT       NOT NULL COMMENT 'LLM服务ID（业务ID）',
    `model`             VARCHAR(100) NOT NULL COMMENT '实际调用的模型名',
    `prompt_tokens`     INT          NOT NULL DEFAULT 0 COMMENT '输入Token数',
    `completion_tokens` INT          NOT NULL DEFAULT 0 COMMENT '输出Token数',
    `total_tokens`      INT          NOT NULL DEFAULT 0 COMMENT '总Token数',
    `request_id`        VARCHAR(64)  DEFAULT NULL COMMENT '请求追踪ID',
    `status`            VARCHAR(16)  NOT NULL DEFAULT 'SUCCESS' COMMENT '状态：SUCCESS / ABORTED / FAIL',
    `usage_source`      VARCHAR(16)  NOT NULL DEFAULT 'EXACT' COMMENT 'usage来源：EXACT / ESTIMATED / UNKNOWN',
    `event_id`          VARCHAR(64)  DEFAULT NULL COMMENT '消息幂等键',
    `request_started_at` DATETIME(3) DEFAULT NULL COMMENT '网关请求开始时间',
    `input_tokens` BIGINT DEFAULT NULL,
    `cached_input_tokens` BIGINT DEFAULT NULL,
    `cache_write_input_tokens` BIGINT DEFAULT NULL,
    `output_tokens` BIGINT DEFAULT NULL,
    `normalized_total_tokens` BIGINT DEFAULT NULL,
    `usage_parser` VARCHAR(40) DEFAULT NULL,
    `pricing_id` BIGINT DEFAULT NULL,
    `billing_mode` VARCHAR(16) DEFAULT NULL,
    `price_period_type` VARCHAR(16) DEFAULT NULL,
    `price_period_id` BIGINT DEFAULT NULL,
    `price_effective_from` DATETIME(3) DEFAULT NULL,
    `price_effective_to` DATETIME(3) DEFAULT NULL,
    `cache_miss_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `cache_hit_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `output_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `request_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `estimated_cost_fen` DECIMAL(38,18) DEFAULT NULL,
    `cost_status` VARCHAR(24) NOT NULL DEFAULT 'UNPRICED',
    `currency` CHAR(3) DEFAULT NULL,
    `usage_details_json` JSON DEFAULT NULL,
    `create_time`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `requested_model`   VARCHAR(100) DEFAULT NULL COMMENT '原始请求模型别名（如 auto；固定调用为空）',
    `route_strategy`    VARCHAR(24)  DEFAULT NULL COMMENT '智能路由生效策略（非路由调用为空）',
    PRIMARY KEY (`id`),
    KEY `idx_user_tenant_time` (`user_id`, `tenant_id`, `create_time`),
    KEY `idx_usage_user_cleanup` (`user_id`,`id`),
    KEY `idx_tenant_time` (`tenant_id`, `create_time`),
    KEY `idx_usage_tenant_started` (`tenant_id`, `request_started_at`),
    KEY `idx_usage_tenant_cost_started` (`tenant_id`, `cost_status`, `request_started_at`),
    KEY `idx_usage_tenant_user_cost_started` (`tenant_id`, `user_id`, `cost_status`, `request_started_at`),
    KEY `idx_usage_personal_started`(user_id,request_started_at,id),
    UNIQUE KEY `uk_token_usage_event_id` (`event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Token消耗记录表';

CREATE TABLE IF NOT EXISTS `t_token_usage_cost` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `usage_id` BIGINT NOT NULL COMMENT 'Token用量事实主键ID',
    `pricing_id` BIGINT DEFAULT NULL COMMENT '定价版本业务ID快照',
    `billing_mode` VARCHAR(16) DEFAULT NULL COMMENT '计费模式快照',
    `price_period_type` VARCHAR(16) DEFAULT NULL COMMENT '价格时段类型快照',
    `price_period_id` BIGINT DEFAULT NULL COMMENT '价格时段业务ID快照',
    `price_effective_from` DATETIME(3) DEFAULT NULL COMMENT '定价生效时间快照',
    `price_effective_to` DATETIME(3) DEFAULT NULL COMMENT '定价失效时间快照',
    `cache_miss_input_price_fen` DECIMAL(30,12) DEFAULT NULL COMMENT '缓存未命中输入单价快照，分/百万Token',
    `cache_hit_input_price_fen` DECIMAL(30,12) DEFAULT NULL COMMENT '缓存命中输入单价快照，分/百万Token',
    `output_price_fen` DECIMAL(30,12) DEFAULT NULL COMMENT '输出单价快照，分/百万Token',
    `request_price_fen` DECIMAL(30,12) DEFAULT NULL COMMENT '单次请求价格快照，分',
    `estimated_cost_fen` DECIMAL(38,18) DEFAULT NULL COMMENT '预估费用，分',
    `cost_status` VARCHAR(24) NOT NULL COMMENT 'CALCULATED/UNCALCULABLE/UNPRICED/NOT_CHARGEABLE',
    `currency` CHAR(3) DEFAULT NULL COMMENT '计费币种',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_token_usage_cost_usage` (`usage_id`),
    KEY `idx_token_usage_cost_status` (`cost_status`),
    CONSTRAINT `fk_token_usage_cost_usage` FOREIGN KEY (`usage_id`) REFERENCES `t_token_usage` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Token用量费用快照表';

CREATE TABLE IF NOT EXISTS `t_token_usage_hourly_agg` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `tenant_id` BIGINT NOT NULL COMMENT '租户业务ID',
    `user_id` BIGINT NOT NULL COMMENT '用户业务ID',
    `api_key_id` BIGINT NOT NULL COMMENT 'API Key业务ID',
    `service_id` BIGINT NOT NULL COMMENT 'LLM服务业务ID',
    `model` VARCHAR(100) NOT NULL COMMENT '实际调用模型名快照',
    `bucket_start` DATETIME NOT NULL COMMENT 'Asia/Shanghai小时桶起点',
    `input_tokens` BIGINT NOT NULL DEFAULT 0 COMMENT '输入Token合计',
    `cached_input_tokens` BIGINT NOT NULL DEFAULT 0 COMMENT '缓存命中输入Token合计',
    `cache_write_input_tokens` BIGINT NOT NULL DEFAULT 0 COMMENT '缓存写入输入Token合计',
    `output_tokens` BIGINT NOT NULL DEFAULT 0 COMMENT '输出Token合计',
    `total_tokens` BIGINT NOT NULL DEFAULT 0 COMMENT '总Token合计',
    `request_count` BIGINT NOT NULL DEFAULT 0 COMMENT '终态请求数',
    `success_request_count` BIGINT NOT NULL DEFAULT 0 COMMENT '成功请求数',
    `exact_usage_count` BIGINT NOT NULL DEFAULT 0 COMMENT '精确用量请求数',
    `estimated_usage_count` BIGINT NOT NULL DEFAULT 0 COMMENT '预估用量请求数',
    `unknown_usage_count` BIGINT NOT NULL DEFAULT 0 COMMENT '未知用量请求数',
    `estimated_cost_fen` DECIMAL(38,18) NOT NULL DEFAULT 0 COMMENT '可计算预估费用合计，分',
    `calculated_count` BIGINT NOT NULL DEFAULT 0 COMMENT '费用已计算请求数',
    `unpriced_count` BIGINT NOT NULL DEFAULT 0 COMMENT '未启用计费请求数',
    `uncalculable_count` BIGINT NOT NULL DEFAULT 0 COMMENT '费用无法计算请求数',
    `not_chargeable_count` BIGINT NOT NULL DEFAULT 0 COMMENT '不可计费请求数',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_usage_hourly_grain` (`tenant_id`,`user_id`,`api_key_id`,`service_id`,`model`,`bucket_start`),
    KEY `idx_usage_hourly_tenant_bucket` (`tenant_id`,`bucket_start`),
    KEY `idx_usage_hourly_tenant_user_bucket` (`tenant_id`,`user_id`,`bucket_start`),
    KEY `idx_usage_hourly_user` (`user_id`,`id`),
    KEY `idx_usage_hourly_tenant_apikey_bucket` (`tenant_id`,`api_key_id`,`bucket_start`),
    KEY `idx_usage_hourly_tenant_service_bucket` (`tenant_id`,`service_id`,`bucket_start`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Token用量小时预聚合表';

-- ============================================
-- 7.0.1 计费用量事件持久化发送表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_token_usage_outbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `event_id` VARCHAR(64) NOT NULL COMMENT '稳定事件ID',
    `tenant_id` BIGINT NOT NULL COMMENT '租户ID',
    `user_id` BIGINT DEFAULT NULL COMMENT '用量所属用户业务ID',
    `event_type` VARCHAR(40) NOT NULL COMMENT 'RocketMQ 标签',
    `message_key` VARCHAR(128) NOT NULL COMMENT 'RocketMQ 顺序键',
    `payload_json` JSON NOT NULL COMMENT '不可变事件载荷',
    `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/CLAIMED/RETRY/FAILED/PUBLISHED',
    `attempt_count` INT NOT NULL DEFAULT 0 COMMENT '发送尝试次数',
    `next_retry_at` DATETIME(3) NOT NULL COMMENT '下次可重试时间',
    `claim_owner` VARCHAR(64) DEFAULT NULL COMMENT '声明实例',
    `claim_expires_at` DATETIME(3) DEFAULT NULL COMMENT '声明租约到期时间',
    `last_error` VARCHAR(2000) DEFAULT NULL COMMENT '最近发送错误',
    `published_at` DATETIME(3) DEFAULT NULL COMMENT 'Broker确认接收时间',
    `reconciled_at` DATETIME(3) DEFAULT NULL COMMENT '事实表对账完成时间',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_token_usage_outbox_event` (`event_id`),
    KEY `idx_usage_outbox_claim` (`status`, `next_retry_at`, `claim_expires_at`, `id`),
    KEY `idx_usage_outbox_retention` (`status`, `reconciled_at`),
    KEY `idx_usage_outbox_tenant` (`tenant_id`, `event_id`),
    KEY `idx_usage_outbox_user` (`user_id`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='计费用量事件持久化发送表';

-- 聚合重建与注销删除共用的事务锁；必须初始化固定行。
CREATE TABLE IF NOT EXISTS `t_usage_projection_guard` (
    `id` INT NOT NULL COMMENT '统计投影锁标识',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='统计投影事务锁';
INSERT IGNORE INTO `t_usage_projection_guard` (`id`) VALUES (1);

-- ============================================
-- 7.0.2 通用可靠领域事件 Outbox
-- ============================================
CREATE TABLE IF NOT EXISTS `t_domain_event_outbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `event_id` VARCHAR(64) NOT NULL COMMENT '稳定事件ID',
    `tenant_id` BIGINT NULL COMMENT '租户ID',
    `event_type` VARCHAR(40) NOT NULL COMMENT 'RocketMQ标签',
    `message_key` VARCHAR(128) NOT NULL COMMENT 'RocketMQ顺序路由键',
    `payload_json` JSON NOT NULL COMMENT '不可变事件载荷',
    `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/CLAIMED/RETRY/FAILED/PUBLISHED',
    `attempt_count` INT NOT NULL DEFAULT 0 COMMENT '发送尝试次数',
    `next_retry_at` DATETIME(3) NOT NULL COMMENT '下次可重试时间',
    `claim_owner` VARCHAR(64) DEFAULT NULL COMMENT '声明实例',
    `claim_expires_at` DATETIME(3) DEFAULT NULL COMMENT '声明租约到期时间',
    `last_error` VARCHAR(2000) DEFAULT NULL COMMENT '最近发送或消费错误摘要',
    `published_at` DATETIME(3) DEFAULT NULL COMMENT 'Broker确认接收时间',
    `reconciled_at` DATETIME(3) DEFAULT NULL COMMENT '事实表对账完成时间',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_domain_outbox_event` (`event_id`),
    KEY `idx_domain_outbox_claim` (`status`, `next_retry_at`, `claim_expires_at`, `id`),
    KEY `idx_domain_outbox_retention` (`status`, `reconciled_at`),
    KEY `idx_domain_outbox_tenant` (`tenant_id`, `event_id`),
    destination VARCHAR(128) NULL COMMENT '已校验内部Topic，旧事件为空',
    delay_level INT NULL COMMENT 'Remoting延迟等级',
    retry_until DATETIME(6) NULL COMMENT '新类型事件专属可靠发送截止',
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '规范载荷摘要',
    KEY idx_domain_outbox_type_claim (event_type,status,next_retry_at,claim_expires_at,id),
    CONSTRAINT ck_domain_outbox_scope CHECK (
        (event_type='COST_RECONCILIATION_CONTROL' AND tenant_id IS NULL)
        OR (event_type<>'COST_RECONCILIATION_CONTROL' AND tenant_id IS NOT NULL)),
    CONSTRAINT ck_domain_outbox_delivery CHECK (
        event_type NOT IN ('COST_RECONCILIATION_TASK','COST_RECONCILIATION_CONTROL')
        OR (destination IS NOT NULL AND retry_until IS NOT NULL AND payload_hash IS NOT NULL
            AND delay_level IS NOT NULL AND delay_level BETWEEN 0 AND 18))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='通用可靠领域事件Outbox';

-- ============================================
-- 7.0.3 租户动态事实表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_tenant_activity_log` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID及稳定游标',
    `event_id` VARCHAR(64) NOT NULL COMMENT '幂等事件ID',
    `tenant_id` BIGINT NOT NULL COMMENT '租户ID',
    `category` VARCHAR(32) NOT NULL COMMENT '动态分类',
    `activity_type` VARCHAR(64) NOT NULL COMMENT '动态类型',
    `actor_type` VARCHAR(16) NOT NULL DEFAULT 'USER' COMMENT '动态操作人类型：USER用户，SYSTEM系统',
    `actor_user_id` BIGINT NULL COMMENT '操作人用户业务ID；SYSTEM动态为NULL',
    `actor_username` VARCHAR(64) NOT NULL COMMENT '操作人用户名快照',
    `actor_nickname` VARCHAR(100) DEFAULT NULL COMMENT '操作人昵称快照',
    `target_type` VARCHAR(32) DEFAULT NULL COMMENT '目标对象类型',
    `target_id` VARCHAR(64) DEFAULT NULL COMMENT '目标对象业务ID',
    `target_name` VARCHAR(255) DEFAULT NULL COMMENT '目标对象名称快照',
    `detail_json` JSON NOT NULL COMMENT '白名单化结构详情',
    `schema_version` INT NOT NULL COMMENT '事件结构版本',
    `occurred_at` DATETIME(3) NOT NULL COMMENT '业务发生时间',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '消费落库时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_activity_event` (`event_id`),
    KEY `idx_tenant_activity_timeline` (`tenant_id`, `occurred_at` DESC, `id` DESC),
    KEY `idx_tenant_activity_type_timeline` (`tenant_id`, `activity_type`, `occurred_at` DESC, `id` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户动态事实表';

-- ============================================
-- 7.1 LLM 标签与计费版本
-- ============================================
CREATE TABLE IF NOT EXISTS `t_llm_tag` (
    `tag_code` VARCHAR(40) NOT NULL,
    `display_name` VARCHAR(40) NOT NULL,
    `description` VARCHAR(255) NOT NULL,
    `sort_order` SMALLINT NOT NULL,
    PRIMARY KEY (`tag_code`),
    UNIQUE KEY `uk_llm_tag_sort_order` (`sort_order`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM 固定能力标签字典';

CREATE TABLE IF NOT EXISTS `t_llm_service_tag` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `service_id` BIGINT NOT NULL,
    `tag_code` VARCHAR(40) NOT NULL,
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_llm_service_tag` (`service_id`, `tag_code`),
    KEY `idx_llm_service_tag_code` (`tag_code`, `service_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM 服务能力标签关联';

CREATE TABLE IF NOT EXISTS `t_llm_service_pricing` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `pricing_id` BIGINT NOT NULL,
    `tenant_id` BIGINT NOT NULL,
    `service_id` BIGINT NOT NULL,
    `billing_mode` VARCHAR(16) NOT NULL,
    `currency` CHAR(3) NOT NULL DEFAULT 'CNY',
    `base_cache_miss_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `base_cache_hit_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `base_output_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `base_request_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `effective_from` DATETIME(3) NOT NULL,
    `effective_to` DATETIME(3) DEFAULT NULL,
    `created_by` BIGINT NOT NULL,
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_llm_pricing_id` (`pricing_id`),
    KEY `idx_llm_pricing_lookup` (`tenant_id`, `service_id`, `effective_from`, `effective_to`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM 服务不可变计费版本';

CREATE TABLE IF NOT EXISTS `t_llm_pricing_peak_period` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `period_id` BIGINT NOT NULL,
    `pricing_id` BIGINT NOT NULL,
    `weekday_mask` TINYINT UNSIGNED NOT NULL,
    `start_minute` SMALLINT UNSIGNED NOT NULL,
    `end_minute` SMALLINT UNSIGNED NOT NULL,
    `peak_cache_miss_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `peak_cache_hit_input_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `peak_output_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `peak_request_price_fen` DECIMAL(30,12) DEFAULT NULL,
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_llm_peak_period_id` (`period_id`),
    KEY `idx_llm_peak_pricing` (`pricing_id`),
    CHECK (`start_minute` < `end_minute` AND `end_minute` <= 1440)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM 计费高峰期规则';

INSERT INTO `t_llm_tag` (`tag_code`, `display_name`, `description`, `sort_order`) VALUES
('text-generation', '文本生成', '支持文本理解与生成', 1),
('tool-calling', '工具调用', '支持结构化工具调用', 2),
('image-understanding', '图像理解', '支持图像输入和理解', 3),
('image-generation', '图像生成', '支持图像生成', 4),
('video-generation', '视频生成', '支持视频生成', 5),
('embedding', '向量嵌入', '支持文本向量嵌入', 6),
('audio-input', '音频输入', '支持音频输入', 7),
('audio-output', '音频输出', '支持音频输出', 8),
('reasoning', '推理', '支持推理类模型能力', 9),
('structured-output', '结构化输出', '支持结构化输出', 10)
ON DUPLICATE KEY UPDATE `display_name` = VALUES(`display_name`), `description` = VALUES(`description`), `sort_order` = VALUES(`sort_order`);

-- ============================================
-- 8. 通知记录表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_notification` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `notification_id` BIGINT       NOT NULL COMMENT '通知业务ID（雪花）',
    `tenant_id`       BIGINT NULL COMMENT '产生通知的租户ID；本人全局系统通知为NULL',
    `type`            VARCHAR(30)  NOT NULL COMMENT '通知类型：SYSTEM / ANNOUNCEMENT',
    `severity`        VARCHAR(10)  NOT NULL COMMENT '严重程度：INFO / WARNING / CRITICAL',
    `title`           VARCHAR(200) NOT NULL COMMENT '通知标题',
    `content`         TEXT         NOT NULL COMMENT '通知正文',
    `sender_id`       BIGINT       DEFAULT NULL COMMENT '发送者用户ID（系统通知为NULL）',
    `create_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `del_flag`        TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除（0=正常, 1=已删除）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_notification_id` (`notification_id`),
    KEY `idx_tenant_time` (`tenant_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='通知表';

-- ============================================
-- 9. 通知接收人表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_notification_recipient` (
    `id`              BIGINT    NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`         BIGINT    NOT NULL COMMENT '接收用户ID',
    `notification_id` BIGINT    NOT NULL COMMENT '通知业务ID',
    `is_read`         TINYINT   NOT NULL DEFAULT 0 COMMENT '已读状态：0=未读, 1=已读',
    `read_time`       DATETIME  DEFAULT NULL COMMENT '读取时间',
    `create_time`     DATETIME  NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_notification` (`user_id`, `notification_id`),
    KEY `idx_user_read_time` (`user_id`, `is_read`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='通知接收人表';
-- ============================================
-- TODO: 定时任务清理超过3个月的通知记录
-- ============================================

-- ============================================
-- 10. 加入租户审批表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_tenant_join_request` (
    `id`               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `request_id`       BIGINT       NOT NULL COMMENT '申请唯一标识（雪花 ID）',
    `tenant_id`        BIGINT       NOT NULL COMMENT '目标租户 ID（业务 ID）',
    `user_id`          BIGINT       NOT NULL COMMENT '申请人用户 ID（业务 ID）',
    `invite_id`        BIGINT       NOT NULL COMMENT 'FK → t_tenant_invite.id',
    `status`           VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING / APPROVED / REJECTED',
    `reviewed_by`      BIGINT       DEFAULT NULL COMMENT '审批人用户 ID',
    `review_comment`   VARCHAR(255) DEFAULT NULL COMMENT '审批备注',
    `requested_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '申请时间',
    `reviewed_at`      DATETIME     DEFAULT NULL COMMENT '审批时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_request_id` (`request_id`),
    KEY `idx_tenant_status` (`tenant_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户加入审批表';

-- ============================================
-- 11. 登录设备表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_login_device` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `device_id`       VARCHAR(64)  NOT NULL COMMENT '设备唯一标识（SHA-256）',
    `user_id`         BIGINT       NOT NULL COMMENT '用户ID',
    `device_name`     VARCHAR(128) NOT NULL COMMENT '设备名称（如 Windows Chrome）',
    `ip`              VARCHAR(45)  NOT NULL COMMENT '登录IP地址',
    `region`          VARCHAR(64)  DEFAULT NULL COMMENT 'IP所属地理区域',
    `status`          TINYINT      NOT NULL DEFAULT 1 COMMENT '0=已下线, 1=在线',
    `first_login_at`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次登录时间',
    `last_login_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近登录时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_device` (`user_id`, `device_id`),
    KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='登录设备表';

-- ============================================
-- 12. 登录历史表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_login_history` (
    `login_source` VARCHAR(16) NOT NULL DEFAULT 'PASSWORD' COMMENT '登录来源',
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`      BIGINT       NOT NULL COMMENT '用户ID',
    `event_id`     VARCHAR(64)  DEFAULT NULL COMMENT '事件唯一ID（幂等键）',
    `login_time`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '登录时间',
    `device_name`  VARCHAR(128) NOT NULL COMMENT '设备名称',
    `ip`           VARCHAR(45)  NOT NULL COMMENT '登录IP地址',
    `region`       VARCHAR(64)  DEFAULT NULL COMMENT 'IP所属地理区域',
    `result`       VARCHAR(10)  NOT NULL COMMENT '登录结果：SUCCESS / FAIL',
    `fail_reason`  VARCHAR(128) DEFAULT NULL COMMENT '失败原因',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_event_id` (`event_id`),
    KEY `idx_user_time` (`user_id`, `login_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='登录历史表';

-- ============================================
-- 13. 隐私设置表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_user_privacy` (
    `id`            BIGINT  NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`       BIGINT  NOT NULL COMMENT '用户ID',
    `show_bio`      TINYINT NOT NULL DEFAULT 1 COMMENT '公开展示简介：0=否, 1=是',
    `show_region`   TINYINT NOT NULL DEFAULT 1 COMMENT '公开展示地区：0=否, 1=是',
    `show_timezone` TINYINT NOT NULL DEFAULT 1 COMMENT '公开展示时区：0=否, 1=是',
    `create_time`   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户隐私设置表';

-- ============================================
-- 14. 邀请码计数事件去重表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_counter_event` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `event_id`    VARCHAR(64) NOT NULL COMMENT '事件唯一ID（雪花）',
    `invite_id`   BIGINT      NOT NULL COMMENT '邀请码ID（业务ID）',
    `create_time` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '消费时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_event_id` (`event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='邀请码计数事件去重表';

-- ============================================
-- 15. LLM 调用审计索引表
-- ============================================
CREATE TABLE IF NOT EXISTS `t_llm_audit_log` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `request_id`          VARCHAR(64)  NOT NULL COMMENT '请求追踪ID',
    `tenant_id`           BIGINT       NOT NULL COMMENT '租户ID（业务ID）',
    `user_id`             BIGINT       NOT NULL COMMENT '用户ID（业务ID）',
    `api_key_id`          BIGINT       NULL COMMENT 'API Key ID；PlayGround 为空',
    `source`              VARCHAR(16)  NOT NULL DEFAULT 'API_KEY' COMMENT 'API_KEY/PLAYGROUND',
    `service_id`          BIGINT       NOT NULL COMMENT 'LLM服务ID（业务ID）',
    `model`               VARCHAR(100) NOT NULL COMMENT '实际调用模型别名',
    `prompt_preview`      VARCHAR(512) DEFAULT NULL COMMENT '输入 prompt 概略',
    `response_preview`    VARCHAR(512) DEFAULT NULL COMMENT '输出 response 概略',
    `prompt_object_key`   VARCHAR(512) DEFAULT NULL COMMENT '输入 prompt 在 S3 的 objectKey',
    `response_object_key` VARCHAR(512) DEFAULT NULL COMMENT '输出 response 在 S3 的 objectKey',
    `prompt_tokens`       INT          NOT NULL DEFAULT 0 COMMENT '输入Token数',
    `completion_tokens`   INT          NOT NULL DEFAULT 0 COMMENT '输出Token数',
    `total_tokens`        INT          NOT NULL DEFAULT 0 COMMENT '总Token数',
    `latency_ms`          INT          NOT NULL DEFAULT 0 COMMENT '调用耗时（毫秒）',
    `status`              VARCHAR(10)  NOT NULL COMMENT 'SUCCESS / FAIL',
    `error_code`          VARCHAR(20)  DEFAULT NULL COMMENT '失败时的错误码',
    `create_time`         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `requested_model`     VARCHAR(100) DEFAULT NULL COMMENT '原始请求模型别名',
    `route_strategy`      VARCHAR(24)  DEFAULT NULL COMMENT '智能路由生效策略',
    `route_complexity`    VARCHAR(24)  DEFAULT NULL COMMENT '智能路由判定复杂度档位',
    `route_latency_ms`    INT          DEFAULT NULL COMMENT '智能路由决策耗时（毫秒）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_request_id` (`request_id`),
    KEY `idx_tenant_time` (`tenant_id`, `create_time`),
    KEY `idx_user_time` (`user_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型调用审计索引表';

CREATE TABLE IF NOT EXISTS `t_playground_session` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `session_id` BIGINT NOT NULL,
    `tenant_id` BIGINT NOT NULL,
    `owner_user_id` BIGINT NOT NULL,
    `service_id` BIGINT NOT NULL,
    `model_name` VARCHAR(100) NOT NULL,
    `title` VARCHAR(100) NOT NULL DEFAULT '新会话',
    `turn_count` INT NOT NULL DEFAULT 0,
    `generating` TINYINT NOT NULL DEFAULT 0,
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `del_flag` TINYINT NOT NULL DEFAULT 0,
    UNIQUE KEY `uk_playground_session_id` (`session_id`),
    KEY `idx_playground_owner_recent` (`tenant_id`, `owner_user_id`, `del_flag`, `update_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='PlayGround 私有会话';

CREATE TABLE IF NOT EXISTS `t_playground_turn` (
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `turn_id` BIGINT NOT NULL,
    `tenant_id` BIGINT NOT NULL,
    `owner_user_id` BIGINT NOT NULL,
    `session_id` BIGINT NOT NULL,
    `turn_no` INT NOT NULL,
    `idempotency_key` VARCHAR(64) NOT NULL,
    `request_id` VARCHAR(64) NOT NULL,
    `prompt` LONGTEXT NOT NULL,
    `reply` LONGTEXT NULL,
    `status` VARCHAR(16) NOT NULL,
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `finished_at` DATETIME(3) NULL,
    UNIQUE KEY `uk_playground_turn_id` (`turn_id`),
    UNIQUE KEY `uk_playground_turn_no` (`session_id`, `turn_no`),
    UNIQUE KEY `uk_playground_idempotency` (`tenant_id`, `owner_user_id`, `idempotency_key`),
    KEY `idx_playground_turn_owner` (`tenant_id`, `owner_user_id`, `session_id`, `turn_no`),
    KEY `idx_playground_pending` (`status`, `update_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='PlayGround 聊天轮次';

CREATE TABLE IF NOT EXISTS t_playground_workspace (
    id BIGINT PRIMARY KEY AUTO_INCREMENT, workspace_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL, owner_user_id BIGINT NOT NULL, kind VARCHAR(16) NOT NULL,
    title VARCHAR(60) NOT NULL, description VARCHAR(500), payload LONGTEXT NOT NULL,
    revision INT NOT NULL DEFAULT 1, generating INT NOT NULL DEFAULT 0,
    del_flag INT NOT NULL DEFAULT 0, create_time DATETIME(3) NOT NULL, update_time DATETIME(3) NOT NULL,
    UNIQUE KEY uk_workspace (workspace_id), KEY idx_owner (tenant_id,owner_user_id,kind,del_flag,update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_playground_attempt (
    id BIGINT PRIMARY KEY AUTO_INCREMENT, attempt_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL, owner_user_id BIGINT NOT NULL, workspace_id BIGINT NOT NULL,
    round_id VARCHAR(36) NOT NULL, round_no INT NOT NULL, lane_id VARCHAR(36) NOT NULL,
    attempt_no INT NOT NULL, request_id VARCHAR(64) NOT NULL, service_id BIGINT NOT NULL,
    prompt LONGTEXT NOT NULL, reply LONGTEXT, status VARCHAR(16) NOT NULL,
    snapshot LONGTEXT NOT NULL, error_json TEXT, first_content_ms BIGINT, duration_ms BIGINT,
    create_time DATETIME(3) NOT NULL, update_time DATETIME(3) NOT NULL, finished_at DATETIME(3),
    UNIQUE KEY uk_attempt (attempt_id), UNIQUE KEY uk_request (request_id),
    UNIQUE KEY uk_lane_attempt (workspace_id,round_id,lane_id,attempt_no),
    KEY idx_owner_group (tenant_id,owner_user_id,workspace_id,round_no), KEY idx_recovery(status,update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 外部认证表；时间统一使用 UTC。部署前备份并显式执行，无自动 Flyway 迁移。
CREATE TABLE IF NOT EXISTS t_external_identity (
 id BIGINT NOT NULL PRIMARY KEY,
 provider VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 issuer VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 subject VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 external_username VARCHAR(255), display_name VARCHAR(255), email_encrypted VARCHAR(1024),
 email_verified TINYINT NOT NULL DEFAULT 0, binding_version BIGINT NOT NULL DEFAULT 0,
 profile_updated_at DATETIME(3),
 UNIQUE KEY uk_external_subject(provider,issuer,subject)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_user_external_binding (
 id BIGINT NOT NULL PRIMARY KEY, user_id BIGINT NOT NULL, external_identity_id BIGINT NOT NULL,
 provider VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, bound_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_user_provider(user_id,provider), UNIQUE KEY uk_user_identity(user_id,external_identity_id),
 KEY idx_identity_user(external_identity_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_external_auth_flow (
 flow_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 purpose VARCHAR(16) NOT NULL, stage VARCHAR(32) NOT NULL, provider VARCHAR(16) NOT NULL,
 state_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 flow_token_hash CHAR(64) NOT NULL, browser_cookie_hash CHAR(64) NOT NULL,
 external_identity_id BIGINT, identity_binding_version BIGINT, candidate_snapshot VARCHAR(2048),
 target_user_id BIGINT, target_session_id VARCHAR(64), target_token_hash CHAR(64), security_version BIGINT,
 recent_verified_at DATETIME(3), result_user_id BIGINT, result_binding_id BIGINT,
 registration_completed TINYINT NOT NULL DEFAULT 0, session_status VARCHAR(16) NOT NULL DEFAULT 'NOT_STARTED',
 expires_at DATETIME(3) NOT NULL, completed_at DATETIME(3), error_reason VARCHAR(64),
 create_time DATETIME(3) NOT NULL, UNIQUE KEY uk_state_hash(state_hash), KEY idx_flow_cleanup(create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_user_security_guard (
 user_id BIGINT NOT NULL PRIMARY KEY, security_version BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;

INSERT IGNORE INTO t_user_security_guard(user_id,security_version) SELECT user_id,0 FROM t_user;

CREATE TABLE IF NOT EXISTS t_user_email_quota_guard (
 email_hash VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS t_user_external_auth_audit (
 event_id CHAR(32) NOT NULL PRIMARY KEY, action VARCHAR(16) NOT NULL, provider VARCHAR(16),
 user_id BIGINT, external_identity_id BIGINT, binding_id BIGINT, flow_id CHAR(32), operation_id VARCHAR(64),
 outcome VARCHAR(32) NOT NULL, create_time DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
 UNIQUE KEY uk_user_operation(user_id,operation_id), KEY idx_audit_cleanup(create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_cost_budget_invocation (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '接管主键',
    tenant_id BIGINT NOT NULL COMMENT '租户标识',
    api_key_id BIGINT NULL COMMENT 'API Key业务ID；PLAYGROUND调用为NULL',
    source VARCHAR(16) NOT NULL DEFAULT 'API_KEY' COMMENT '调用来源：API_KEY/PLAYGROUND',
    request_id VARCHAR(64) NOT NULL COMMENT '逻辑请求标识',
    event_id VARCHAR(64) NOT NULL COMMENT '预分配稳定终态标识',
    request_started_at DATETIME(6) NOT NULL COMMENT '上海请求开始时间',
    owner_id VARCHAR(64) NOT NULL COMMENT '实例标识',
    owner_generation VARCHAR(64) NOT NULL COMMENT '启动代次',
    state VARCHAR(24) NOT NULL COMMENT 'RUNNING/FINALIZING/SETTLED/UNKNOWN/NO_UPSTREAM',
    lease_until DATETIME(6) NULL COMMENT '执行租约',
    last_heartbeat_at DATETIME(6) NULL COMMENT '执行心跳',
    last_error_code VARCHAR(64) NULL COMMENT '恢复原因',
    failure_stage VARCHAR(32) NULL COMMENT '首个真实终态失败阶段；恢复观察不写入',
    failure_code VARCHAR(64) NULL COMMENT '首个真实终态错误码',
    update_time DATETIME(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY(id),
    UNIQUE KEY uk_budget_invocation_request(request_id),
    UNIQUE KEY uk_budget_invocation_event(event_id),
    KEY idx_budget_invocation_tenant(tenant_id,request_started_at,state,id),
    KEY idx_budget_invocation_key(tenant_id,api_key_id,request_started_at,state),
    KEY idx_budget_invocation_recovery(state,update_time),
    original_user_id BIGINT NULL COMMENT '原调用用户，历史已终结未采集记录可空',
    reconciliation_generation BIGINT NOT NULL DEFAULT 0 COMMENT '采集代次，零保留旧恢复',
    reconciliation_disposition VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin
        NOT NULL DEFAULT 'CLEAR' COMMENT 'CLEAR/TRACKING/CASE',
    KEY idx_invocation_reconciliation
        (reconciliation_generation,reconciliation_disposition,tenant_id,lease_until,id),
    CONSTRAINT ck_invocation_reconciliation CHECK (
        reconciliation_generation>=0 AND reconciliation_disposition IN ('CLEAR','TRACKING','CASE')
        AND (reconciliation_disposition='CLEAR' OR original_user_id IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='成本调用接管及异常栅栏';

CREATE TABLE IF NOT EXISTS t_cost_budget_settlement (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '账本主键',
    event_id VARCHAR(64) NOT NULL COMMENT '稳定终态标识',
    tenant_id BIGINT NOT NULL COMMENT '租户标识',
    user_id BIGINT NOT NULL COMMENT '用户标识',
    api_key_id BIGINT NULL COMMENT 'API Key业务ID；PLAYGROUND调用为NULL',
    service_id BIGINT NOT NULL COMMENT '实际服务标识',
    source VARCHAR(16) NOT NULL COMMENT '调用来源：API_KEY/PLAYGROUND',
    operation VARCHAR(40) NOT NULL COMMENT '能力',
    request_id VARCHAR(64) NOT NULL COMMENT '逻辑请求标识',
    request_started_at DATETIME(6) NOT NULL COMMENT '上海请求开始时间',
    cost_status VARCHAR(24) NOT NULL COMMENT '原费用状态：CALCULATED/UNPRICED/UNCALCULABLE/NOT_CHARGEABLE',
    estimated_cost_fen DECIMAL(38,18) NULL COMMENT '原始预估费用，分',
    currency VARCHAR(8) NOT NULL COMMENT '币种',
    event_payload_json LONGTEXT NOT NULL COMMENT '可重放费用终态',
    payload_hash CHAR(64) NOT NULL COMMENT '不可变快照摘要',
    budget_applied TINYINT NOT NULL DEFAULT 0 COMMENT '租户、Key与模型累计及LIVE Outbox是否已在同一事务提交：0否，1是',
    origin VARCHAR(24) NOT NULL COMMENT '账本来源：LIVE实时结算，HISTORY_IMPORT历史导入',
    create_time DATETIME(6) NOT NULL COMMENT '暂存时间',
    applied_at DATETIME(6) NULL COMMENT '同步结算时间',
    PRIMARY KEY(id),
    UNIQUE KEY uk_budget_settlement_event(event_id),
    UNIQUE KEY uk_budget_settlement_request(tenant_id,source,request_id),
    KEY idx_budget_settlement_tenant(tenant_id,request_started_at,id),
    KEY idx_budget_settlement_rebuild(tenant_id,api_key_id,request_started_at,id),
    KEY idx_budget_settlement_pending(budget_applied,id),
    KEY idx_budget_settlement_model(tenant_id,service_id,request_started_at,id),
    KEY idx_settlement_confirmed (tenant_id,budget_applied,cost_status,request_started_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='成本同步不可变账本';

CREATE TABLE IF NOT EXISTS t_cost_budget_period (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '累计主键',
    tenant_id BIGINT NOT NULL COMMENT '租户标识',
    scope_type VARCHAR(16) NOT NULL COMMENT '预算作用域：TENANT租户，API_KEY个人密钥，LLM模型服务',
    scope_id BIGINT NOT NULL COMMENT '对应作用域的租户、API Key或模型服务业务ID',
    period_type VARCHAR(8) NOT NULL COMMENT 'DAY/WEEK/MONTH',
    period_start DATETIME(6) NOT NULL COMMENT '上海周期开始，含',
    period_end DATETIME(6) NOT NULL COMMENT '上海周期结束，不含',
    used_cost_fen DECIMAL(65,18) NOT NULL DEFAULT 0 COMMENT '原精度已用费用，分',
    calculated_count BIGINT NOT NULL DEFAULT 0 COMMENT '已计算数量',
    unpriced_count BIGINT NOT NULL DEFAULT 0 COMMENT '未计价数量',
    uncalculable_count BIGINT NOT NULL DEFAULT 0 COMMENT '不可计算数量',
    not_chargeable_count BIGINT NOT NULL DEFAULT 0 COMMENT '不计费数量',
    rebuild_version BIGINT NOT NULL DEFAULT 0 COMMENT '累计覆盖重建次数；不属于配置版本',
    update_time DATETIME(6) NOT NULL COMMENT '更新时间',
    PRIMARY KEY(id),
    UNIQUE KEY uk_budget_period(tenant_id,scope_type,scope_id,period_type,period_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='成本日周月持久化累计';

CREATE TABLE IF NOT EXISTS t_sms_send_record (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '发送记录主键',
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '调用方幂等请求标识',
    request_fingerprint VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '带pepper的请求摘要',
    scene VARCHAR(64) NOT NULL COMMENT '服务端发信业务场景',
    user_id BIGINT NULL COMMENT '可信业务用户',
    tenant_id BIGINT NULL COMMENT '可信业务租户',
    provider VARCHAR(16) NOT NULL COMMENT '实际服务商',
    recipient_encrypted VARCHAR(2048) NOT NULL COMMENT '收件人AES-GCM密文',
    recipient_hash VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '收件人带pepper查询哈希',
    status VARCHAR(16) NOT NULL COMMENT 'QUEUED/SUBMITTING/ACCEPTED/REJECTED/UNKNOWN/EXPIRED；不表示送达',
    provider_request_id VARCHAR(128) NULL COMMENT '服务商请求标识',
    provider_message_id VARCHAR(128) NULL COMMENT '服务商消息或回执标识',
    error_code VARCHAR(128) NULL COMMENT '脱敏协议错误码',
    duration_ms BIGINT NULL COMMENT '调用耗时毫秒',
    create_time DATETIME(3) NOT NULL COMMENT '持久化受理时间',
    update_time DATETIME(3) NOT NULL COMMENT '最后更新记录时间',
    sign_name VARCHAR(50) NOT NULL COMMENT '短信签名',
    template_code VARCHAR(64) NOT NULL COMMENT '模板代码',
    payload_encrypted MEDIUMTEXT NULL COMMENT '短期任务载荷AES-GCM密文，终态清空',
    deadline_at DATETIME(3) NULL COMMENT '任务执行截止时间',
    next_attempt_at DATETIME(3) NULL COMMENT '下次允许认领时间',
    attempt_count INT NOT NULL DEFAULT 0 COMMENT '已认领执行次数',
    execution_token VARCHAR(64) NULL COMMENT '本次执行CAS标识',
    PRIMARY KEY (id),
    UNIQUE KEY uk_sms_send_request (request_id),
    KEY idx_sms_send_recipient_time (recipient_hash, create_time),
    KEY idx_sms_send_status_time (status, create_time),
    KEY idx_sms_task_due (status, next_attempt_at, id),
    KEY idx_sms_task_deadline (status, deadline_at),
    KEY idx_sms_task_stale (status, update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='短信服务商调用记录，不表示送达';

CREATE TABLE IF NOT EXISTS t_email_send_record (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '发送记录主键',
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '调用方幂等请求标识',
    request_fingerprint VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '带pepper的请求摘要',
    scene VARCHAR(64) NOT NULL COMMENT '服务端发信业务场景',
    user_id BIGINT NULL COMMENT '可信业务用户',
    tenant_id BIGINT NULL COMMENT '可信业务租户',
    provider VARCHAR(16) NOT NULL COMMENT '实际服务商',
    recipient_encrypted VARCHAR(2048) NOT NULL COMMENT '收件人AES-GCM密文',
    recipient_hash VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '收件人带pepper查询哈希',
    status VARCHAR(16) NOT NULL COMMENT 'QUEUED/SUBMITTING/ACCEPTED/REJECTED/UNKNOWN/EXPIRED；不表示送达',
    provider_request_id VARCHAR(128) NULL COMMENT '服务商请求标识',
    provider_message_id VARCHAR(128) NULL COMMENT '服务商消息或回执标识',
    error_code VARCHAR(128) NULL COMMENT '脱敏协议错误码',
    duration_ms BIGINT NULL COMMENT '调用耗时毫秒',
    create_time DATETIME(3) NOT NULL COMMENT '持久化受理时间',
    update_time DATETIME(3) NOT NULL COMMENT '最后更新记录时间',
    subject_hash VARCHAR(64) NOT NULL COMMENT '主题带pepper摘要',
    payload_encrypted MEDIUMTEXT NULL COMMENT '短期任务载荷AES-GCM密文，终态清空',
    deadline_at DATETIME(3) NULL COMMENT '任务执行截止时间',
    next_attempt_at DATETIME(3) NULL COMMENT '下次允许认领时间',
    attempt_count INT NOT NULL DEFAULT 0 COMMENT '已认领执行次数',
    execution_token VARCHAR(64) NULL COMMENT '本次执行CAS标识',
    PRIMARY KEY (id),
    UNIQUE KEY uk_email_send_request (request_id),
    KEY idx_email_send_recipient_time (recipient_hash, create_time),
    KEY idx_email_send_status_time (status, create_time),
    KEY idx_email_task_due (status, next_attempt_at, id),
    KEY idx_email_task_deadline (status, deadline_at),
    KEY idx_email_task_stale (status, update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='邮件服务商调用记录，不表示送达';

CREATE TABLE IF NOT EXISTS t_tenant_cost_budget (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '预算配置主键',
    tenant_id BIGINT NOT NULL COMMENT '租户业务ID',
    cost_limit_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '成本限额开关：0关闭，1开启',
    daily_limit_fen DECIMAL(20,0) NULL COMMENT '日限额，整数分；NULL表示不限制日额度',
    weekly_limit_fen DECIMAL(20,0) NULL COMMENT '周限额，整数分；NULL表示不限制周额度',
    monthly_limit_fen DECIMAL(20,0) NULL COMMENT '月限额，整数分；NULL表示不限制月额度',
    warning_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '预警草稿开关；仅租户限额启用时生效',
    warning_threshold_percent INT NOT NULL DEFAULT 80 COMMENT '各周期共用预警阈值，百分比整数',
    warning_channels JSON NOT NULL COMMENT '预警渠道JSON数组：IN_APP/SMS/EMAIL；关闭时保留草稿',
    config_version BIGINT NOT NULL DEFAULT 0 COMMENT '当前配置并发版本；有效配置变更递增，不保存历史版本行',
    cost_data_reason VARCHAR(64) NULL COMMENT '持久化费用故障原因码；NULL表示没有已知故障',
    create_time DATETIME(6) NOT NULL COMMENT '配置首次创建时间，上海时间',
    update_time DATETIME(6) NOT NULL COMMENT '最近配置保存时间，上海时间；费用累计不更新本字段',
    UNIQUE KEY uk_tenant_budget(tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户预算配置与锁';

CREATE TABLE IF NOT EXISTS t_llm_cost_budget (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '预算配置主键',
    tenant_id BIGINT NOT NULL COMMENT '租户业务ID',
    service_id BIGINT NOT NULL COMMENT '模型服务业务ID；同租户每个模型仅保留一条当前配置',
    cost_limit_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '成本限额开关：0关闭，1开启',
    daily_limit_fen DECIMAL(20,0) NULL COMMENT '日限额，整数分；NULL表示不限制日额度',
    weekly_limit_fen DECIMAL(20,0) NULL COMMENT '周限额，整数分；NULL表示不限制周额度',
    monthly_limit_fen DECIMAL(20,0) NULL COMMENT '月限额，整数分；NULL表示不限制月额度',
    warning_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '预警草稿开关；仅限额和价格均启用时生效',
    warning_threshold_percent INT NOT NULL DEFAULT 80 COMMENT '各周期共用预警阈值，百分比整数',
    warning_channels JSON NOT NULL COMMENT '预警渠道JSON数组：IN_APP/SMS/EMAIL；关闭时保留草稿',
    config_version BIGINT NOT NULL DEFAULT 0 COMMENT '当前配置并发版本；有效配置变更递增，不保存历史版本行',
    cost_data_reason VARCHAR(64) NULL COMMENT '持久化费用故障原因码；NULL表示没有已知故障',
    create_time DATETIME(6) NOT NULL COMMENT '配置首次创建时间，上海时间',
    update_time DATETIME(6) NOT NULL COMMENT '最近配置保存时间，上海时间；费用累计不更新本字段',
    UNIQUE KEY uk_llm_budget(tenant_id,service_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型预算配置与锁';

CREATE TABLE IF NOT EXISTS t_cost_budget_invocation_model (
    request_id VARCHAR(64) NOT NULL COMMENT '逻辑调用请求ID；关联调用接管记录',
    tenant_id BIGINT NOT NULL COMMENT '调用所属租户业务ID',
    service_id BIGINT NOT NULL COMMENT '实际上游调用参与的模型服务业务ID',
    first_registered_at DATETIME(6) NOT NULL COMMENT '该请求首次登记此模型的时间；发送上游前登记，上海时间',
    PRIMARY KEY(request_id,service_id),
    KEY idx_invocation_model(tenant_id,service_id,request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='上游发送前模型参与证据';

CREATE TABLE IF NOT EXISTS t_llm_cost_alert_event (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '告警事实主键',
    event_id VARCHAR(64) NOT NULL COMMENT '稳定告警业务ID；用于Outbox与派发幂等',
    tenant_id BIGINT NOT NULL COMMENT '租户业务ID',
    scope_type VARCHAR(16) NOT NULL COMMENT 'LLM或TENANT',
    scope_id BIGINT NOT NULL COMMENT '作用域对象业务ID',
    scope_name VARCHAR(128) NOT NULL COMMENT '触发时对象名称快照',
    service_id BIGINT NULL COMMENT '仅LLM填写模型服务ID',
    period_type VARCHAR(8) NOT NULL COMMENT '自然周期：DAY/WEEK/MONTH',
    period_start DATETIME(6) NOT NULL COMMENT '自然周期起点，包含，上海时间',
    period_end DATETIME(6) NOT NULL COMMENT '自然周期终点，不包含，上海时间',
    event_type VARCHAR(16) NOT NULL COMMENT '告警类型：WARNING预警，LIMIT达限',
    triggered_at DATETIME(6) NOT NULL COMMENT '首次触发时间，上海时间',
    limit_fen DECIMAL(20,0) NOT NULL COMMENT '触发时限额快照，整数分',
    used_cost_fen DECIMAL(65,18) NOT NULL COMMENT '触发时累计费用快照，分，保留原精度',
    remaining_cost_fen DECIMAL(65,18) NOT NULL COMMENT '触发时剩余额度快照，分，最低为0',
    threshold_percent INT NOT NULL COMMENT '触发时预警百分比阈值快照',
    config_version BIGINT NOT NULL COMMENT '触发时配置版本快照；不参与周期告警去重',
    channels_json JSON NOT NULL COMMENT '触发时渠道JSON数组；达限强制IN_APP/SMS/EMAIL',
    tenant_name VARCHAR(128) NOT NULL COMMENT '触发时租户名称快照',
    service_name VARCHAR(128) NULL COMMENT '触发时模型服务名称快照',
    retry_at DATETIME(6) NULL COMMENT '触发时最晚模型预算恢复时间；无命中时NULL，上海时间',
    activity_enabled_snapshot TINYINT NOT NULL COMMENT '触发时租户动态记录开关快照：0关闭，1开启',
    activity_event_id VARCHAR(64) NOT NULL COMMENT '固定租户动态事件ID；用于动态去重',
    notification_id BIGINT NOT NULL COMMENT '固定站内公告ID；用于公告去重',
    status VARCHAR(24) NOT NULL COMMENT '事件登记状态；收件人与渠道派发状态保存在任务表',
    create_time DATETIME(6) NOT NULL COMMENT '告警事实创建时间，上海时间',
    update_time DATETIME(6) NOT NULL COMMENT '事件记录更新时间，上海时间',
    UNIQUE KEY uk_cost_alert_event(event_id),
    UNIQUE KEY uk_cost_alert_period(tenant_id,scope_type,scope_id,period_type,period_start,event_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='按模型自然周期唯一告警事实';

CREATE TABLE IF NOT EXISTS t_llm_cost_alert_delivery (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '派发任务自增主键',
    event_id VARCHAR(64) NOT NULL COMMENT '所属告警业务ID',
    channel VARCHAR(16) NOT NULL COMMENT '派发渠道：IN_APP/SMS/EMAIL；ACTIVITY表示租户动态',
    recipient_user_id BIGINT NOT NULL COMMENT '快照收件人业务ID；系统任务或无收件人占位为0',
    contact_hash VARCHAR(64) NULL COMMENT '触发时联系方式查询摘要；无联系方式时NULL',
    dispatch_contact_hash VARCHAR(64) NULL COMMENT '实际外发地址唯一摘要；重复地址非主任务为NULL',
    contact_encrypted VARCHAR(2048) NULL COMMENT '触发时联系方式AES-GCM密文；站内或无联系方式时NULL',
    canonical_delivery_id BIGINT NULL COMMENT '重复联系方式对应的主派发任务ID；主任务为NULL',
    request_id VARCHAR(64) NOT NULL COMMENT '固定消息请求ID；重试复用，禁止换ID重发',
    status VARCHAR(24) NOT NULL COMMENT '任务状态：PENDING/RETRY_WAIT/CLAIMED/QUEUED/ACCEPTED/REJECTED/UNKNOWN/EXPIRED/SKIPPED/CANCELLED',
    reason_code VARCHAR(64) NULL COMMENT '脱敏的跳过、取消、失败或恢复原因码',
    attempt_count INT NOT NULL DEFAULT 0 COMMENT '本地外发派发认领次数；不等同于供应商实际发送次数',
    next_retry_at DATETIME(6) NOT NULL COMMENT '下次允许认领时间，上海时间',
    execution_token VARCHAR(64) NULL COMMENT '本次认领CAS标识；防止过期执行者覆盖新结果',
    lease_until DATETIME(6) NULL COMMENT '本地派发认领租约终点，上海时间',
    create_time DATETIME(6) NOT NULL COMMENT '任务创建时间，上海时间',
    update_time DATETIME(6) NOT NULL COMMENT '最近任务状态更新时间，上海时间',
    UNIQUE KEY uk_cost_delivery_user(event_id,channel,recipient_user_id),
    UNIQUE KEY uk_cost_delivery_contact(event_id,channel,dispatch_contact_hash),
    UNIQUE KEY uk_cost_delivery_request(request_id),
    KEY idx_cost_delivery_pending(status,next_retry_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='告警收件人快照与渠道结果';

CREATE TABLE t_personal_cost_alert_config (
    user_id BIGINT NOT NULL PRIMARY KEY COMMENT '费用预警设置所属用户业务ID',
    daily_enabled BOOLEAN NOT NULL DEFAULT FALSE COMMENT '每日费用预警开关，与每周开关独立',
    daily_threshold_fen DECIMAL(20,0) NULL COMMENT '每日预警金额，单位整数分；未设置时为NULL',
    weekly_enabled BOOLEAN NOT NULL DEFAULT FALSE COMMENT '每周费用预警开关，与每日开关独立',
    weekly_threshold_fen DECIMAL(20,0) NULL COMMENT '每周预警金额，单位整数分；未设置时为NULL',
    channels_json JSON NOT NULL COMMENT '日周共用通知渠道数组：IN_APP、SMS、EMAIL',
    config_version BIGINT NOT NULL COMMENT '配置乐观锁版本，用于拒绝并发覆盖',
    create_time DATETIME(3) NOT NULL COMMENT '设置创建时间，北京时间',
    update_time DATETIME(3) NOT NULL COMMENT '设置最近修改时间，北京时间'
) ENGINE=InnoDB COMMENT='用户个人费用预警设置';

CREATE TABLE t_personal_usage_projection (
    user_id BIGINT NOT NULL COMMENT '原始用量事实所属用户业务ID',
    usage_id BIGINT NOT NULL COMMENT '原始模型用量事实ID，对应t_token_usage.id',
    source VARCHAR(24) NULL COMMENT '调用来源：API_KEY或PLAYGROUND；历史缺失时为NULL',
    tenant_id BIGINT NULL COMMENT '调用所属租户业务ID，参与逻辑请求去重；历史缺失时为NULL',
    request_id VARCHAR(128) NULL COMMENT '逻辑请求ID，参与来源和租户范围内去重；历史缺失时为NULL',
    logical_key CHAR(64) NULL COMMENT '来源、租户和请求ID的SHA-256；重复候选或身份缺失时为NULL',
    canonical_usage_id BIGINT NOT NULL COMMENT '同用户同逻辑调用的首条事实ID；首条指向自身',
    status VARCHAR(24) NOT NULL COMMENT '投影状态：PENDING待处理、APPLIED已贡献、DUPLICATE重复、FAILED失败',
    attempt_count INT NOT NULL DEFAULT 0 COMMENT '投影处理失败次数，用于重试退避和终止判断',
    next_retry_at DATETIME(3) NOT NULL COMMENT '下次允许处理时间，北京时间',
    last_error_code VARCHAR(64) NULL COMMENT '最近一次投影失败原因码，不存敏感错误详情',
    projected_at DATETIME(3) NULL COMMENT '投影处理完成时间，北京时间；尚未完成时为NULL',
    create_time DATETIME(3) NOT NULL COMMENT '原始事实进入投影工作队列的时间，北京时间',
    PRIMARY KEY(user_id,usage_id),
    UNIQUE KEY uk_personal_logical(user_id,logical_key),
    KEY idx_personal_projection_due(status,next_retry_at,user_id,usage_id)
) ENGINE=InnoDB COMMENT='用户模型用量投影工作项与逻辑调用去重记录';

CREATE TABLE t_personal_usage_daily (
    user_id BIGINT NOT NULL COMMENT '模型用量统计所属用户业务ID，汇总所有租户',
    usage_date DATE NOT NULL COMMENT '逻辑请求开始日期，按北京时间归属',
    success_count BIGINT NOT NULL COMMENT '当日去重后的成功逻辑调用次数',
    known_cost_fen DECIMAL(38,18) NOT NULL COMMENT '当日已知预估费用累计，单位分，保留原始精度',
    unknown_cost_count BIGINT NOT NULL COMMENT '当日费用尚不可确定的去重逻辑调用次数',
    updated_at DATETIME(3) NOT NULL COMMENT '最近一次日汇总贡献时间，北京时间',
    PRIMARY KEY(user_id,usage_date)
) ENGINE=InnoDB COMMENT='用户模型用量与已知费用日汇总';

CREATE TABLE t_personal_cost_alert_event (
    event_id VARCHAR(32) NOT NULL PRIMARY KEY COMMENT '稳定的费用预警事件业务ID',
    user_id BIGINT NOT NULL COMMENT '预警所属用户业务ID，也是唯一收件人',
    period_type VARCHAR(8) NOT NULL COMMENT '预警周期类型：DAY每日、WEEK每周',
    period_start DATETIME(3) NOT NULL COMMENT '预警周期开始时间，含；北京时间',
    period_end DATETIME(3) NOT NULL COMMENT '预警周期结束时间，不含；北京时间',
    triggered_at DATETIME(3) NOT NULL COMMENT '达到阈值并生成预警事实的时间，北京时间',
    threshold_fen DECIMAL(20,0) NOT NULL COMMENT '触发时预警金额快照，单位整数分',
    known_cost_fen DECIMAL(38,18) NOT NULL COMMENT '触发时已知预估费用快照，单位分，保留原始精度',
    cost_complete BOOLEAN NOT NULL COMMENT '触发时费用统计是否完整的快照',
    config_version BIGINT NOT NULL COMMENT '触发时费用预警设置版本快照',
    channels_json JSON NOT NULL COMMENT '触发时所选通知渠道数组快照：IN_APP、SMS、EMAIL',
    notification_id BIGINT NOT NULL COMMENT '固定的站内通知业务ID，用于重复派发幂等',
    UNIQUE KEY uk_personal_alert_period(user_id,period_type,period_start)
) ENGINE=InnoDB COMMENT='用户个人费用预警触发事实与配置快照';

CREATE TABLE t_personal_cost_alert_delivery (
    delivery_id BIGINT NOT NULL PRIMARY KEY COMMENT '费用预警渠道派发任务业务ID',
    event_id VARCHAR(32) NOT NULL COMMENT '所属费用预警事件业务ID',
    recipient_user_id BIGINT NOT NULL COMMENT '收件用户业务ID，仅允许预警所属本人',
    channel VARCHAR(16) NOT NULL COMMENT '通知渠道：IN_APP站内信、SMS短信、EMAIL邮件',
    request_id CHAR(64) NOT NULL COMMENT '事件、渠道和收件人的SHA-256请求ID；重试复用',
    status VARCHAR(24) NOT NULL COMMENT '派发状态：PENDING/RETRY_WAIT/CLAIMED/QUEUED/ACCEPTED/REJECTED/UNKNOWN/EXPIRED/CANCELLED',
    attempt_count INT NOT NULL COMMENT '本地消息入队尝试次数，不等同于供应商发送次数',
    next_retry_at DATETIME(3) NOT NULL COMMENT '下次允许派发时间，北京时间',
    execution_token VARCHAR(36) NULL COMMENT '本次派发认领令牌，防止过期执行者覆盖结果',
    lease_until DATETIME(3) NULL COMMENT '本次派发认领租约截止时间，北京时间',
    contact_hash VARCHAR(64) NULL COMMENT '入队时本人联系方式摘要，用于识别联系方式变更',
    send_permitted_at DATETIME(3) NULL COMMENT '当前消息尝试的发送许可提交时间，北京时间',
    permitted_send_token VARCHAR(36) NULL COMMENT '已获发送许可的消息执行令牌',
    permitted_send_attempt INT NULL COMMENT '已获发送许可的消息尝试序号',
    cancel_requested_at DATETIME(3) NULL COMMENT '取消意图记录时间，北京时间；阻止后续尝试复活',
    reason_code VARCHAR(64) NULL COMMENT '派发取消、失败或恢复原因码，不存敏感详情',
    create_time DATETIME(3) NOT NULL COMMENT '派发任务创建时间，北京时间',
    update_time DATETIME(3) NOT NULL COMMENT '派发任务最近更新时间，北京时间',
    UNIQUE KEY uk_personal_delivery_channel(event_id,channel),
    UNIQUE KEY uk_personal_delivery_request(request_id),
    KEY idx_personal_delivery_due(status,next_retry_at,delivery_id),
    KEY idx_personal_delivery_owner(recipient_user_id,delivery_id)
) ENGINE=InnoDB COMMENT='用户个人费用预警渠道派发与发送许可记录';


-- Skill广场P1增量迁移；仅新增本域表，不重跑历史迁移。时间按UTC写入。

-- 回滚关闭Skillhub入口并保留事实及私有对象；不DROP已发布版本。

CREATE TABLE IF NOT EXISTS t_skill_publisher (
    publisher_id BIGINT NOT NULL COMMENT '公开发布者标识',
    user_id BIGINT NOT NULL COMMENT '所属个人账号',
    handle VARCHAR(32) NOT NULL COMMENT '首次设置后固定的公开标识',
    public_name VARCHAR(80) NOT NULL COMMENT '用户确认公开的作者名称',
    status VARCHAR(24) NOT NULL COMMENT '发布资格：ACTIVE或CLOSED',
    revision BIGINT NOT NULL COMMENT '并发修订号',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (publisher_id),
    UNIQUE KEY uk_skill_publisher_user (user_id),
    UNIQUE KEY uk_skill_publisher_handle (handle)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Publisher';

CREATE TABLE IF NOT EXISTS t_skill (
    skill_id BIGINT NOT NULL COMMENT 'Skill稳定标识',
    publisher_id BIGINT NOT NULL COMMENT '个人发布者标识',
    slug VARCHAR(64) NOT NULL COMMENT '同作者下唯一且发布后固定的标识',
    status VARCHAR(24) NOT NULL COMMENT 'DRAFT、ACTIVE、OWNER_UNPUBLISHED或PLATFORM_DISABLED',
    current_version_id BIGINT NULL COMMENT '当前已批准版本指针',
    creation_version_id BIGINT NULL COMMENT '首次正式版，固定创建来源',
    version_sequence BIGINT NOT NULL DEFAULT 0 COMMENT '已成功发布的节点数量',
    public_revision_id BIGINT NULL COMMENT '当前已批准展示修订',
    latest_release_at DATETIME(3) NULL COMMENT '最近内容版本发布时间',
    revision BIGINT NOT NULL COMMENT '生命周期并发修订号',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (skill_id),
    UNIQUE KEY uk_skill_publisher_slug (publisher_id,slug),
    KEY idx_skill_visible (status,latest_release_at,skill_id),
    KEY idx_skill_publisher (publisher_id,status,skill_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Skill';

CREATE TABLE IF NOT EXISTS t_skill_revision (
    revision_id BIGINT NOT NULL COMMENT '不可变展示修订标识',
    skill_id BIGINT NOT NULL COMMENT '所属Skill',
    name VARCHAR(80) NOT NULL COMMENT '广场展示名称',
    summary VARCHAR(300) NOT NULL COMMENT '广场简短介绍',
    category_id VARCHAR(32) NOT NULL COMMENT '平台主分类标识',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (revision_id),
    KEY idx_skill_revision_category (category_id,revision_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Revision';

CREATE TABLE IF NOT EXISTS t_skill_draft (
    draft_id BIGINT NOT NULL COMMENT '本人草稿标识',
    skill_id BIGINT NOT NULL COMMENT '预留Skill聚合根',
    owner_user_id BIGINT NOT NULL COMMENT '可信会话确定的所有者',
    artifact_id BIGINT NULL COMMENT '已检查READY制品',
    latest_job_id BIGINT NULL COMMENT '当前选定导入任务',
    base_skill_revision BIGINT NULL COMMENT '开始准备时的Skill修订',
    source_version_id BIGINT NULL COMMENT '转正采用的最新草稿节点',
    release_notes VARCHAR(2000) NULL COMMENT '本次后续更新说明',
    metadata_json TEXT NULL COMMENT '有界且已校验的发布表单快照',
    version_label VARCHAR(64) NULL COMMENT '首版平台SemVer',
    status VARCHAR(24) NOT NULL COMMENT 'EDITING、READY、SUBMITTED、CANCELLED或EXPIRED',
    revision BIGINT NOT NULL COMMENT '防止并发编辑覆盖的修订号',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (draft_id),
    UNIQUE KEY uk_skill_draft_skill (skill_id),
    KEY idx_skill_draft_owner (owner_user_id,update_time,draft_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Draft';

CREATE TABLE IF NOT EXISTS t_skill_job (
    job_id BIGINT NOT NULL COMMENT '导入任务标识',
    draft_id BIGINT NOT NULL COMMENT '关联本人草稿',
    owner_user_id BIGINT NOT NULL COMMENT '任务所属账号',
    source_type VARCHAR(16) NOT NULL DEFAULT 'ZIP' COMMENT 'ZIP或GITHUB',
    phase VARCHAR(16) NOT NULL DEFAULT 'VALIDATE' COMMENT 'RESOLVE/FETCH/SELECT/VALIDATE',
    queue_deadline DATETIME(3) NULL COMMENT 'GitHub首次执行前排队截止UTC',
    wait_until DATETIME(3) NULL COMMENT '来源或目录选择等待截止UTC',
    source_key VARCHAR(512) NULL COMMENT '私有且不可覆盖的源包Key',
    source_sha256 CHAR(64) NULL COMMENT '已绑定源ZIP字节摘要',
    source_bytes BIGINT NULL COMMENT '源ZIP实际字节数',
    upload_token VARCHAR(64) NULL COMMENT '上传领取代次，仅服务端使用',
    upload_until DATETIME(3) NULL COMMENT '上传领取截止时间',
    processing_deadline DATETIME(3) NULL COMMENT '上传完成后固定的处理截止时间，UTC',
    execution_token VARCHAR(64) NULL COMMENT 'Worker执行代次',
    lease_until DATETIME(3) NULL COMMENT '执行租约截止时间',
    status VARCHAR(24) NOT NULL COMMENT 'WAITING_UPLOAD、UPLOADING、QUEUED、RUNNING、RETRY_WAIT、SUCCEEDED、FAILED或CANCELLED',
    attempt_count INT NOT NULL COMMENT '已领取执行次数',
    next_retry_at DATETIME(3) NOT NULL COMMENT '下次允许执行时间',
    error_code VARCHAR(64) NULL COMMENT '可机器识别的检查失败原因',
    public_reason VARCHAR(300) NULL COMMENT '不含秘密的失败说明',
    artifact_id BIGINT NULL COMMENT '成功产出的私有制品',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (job_id),
    KEY idx_skill_job_ready (status,next_retry_at,job_id),
    KEY idx_skill_job_lease (status,lease_until,job_id),
    KEY idx_skill_job_owner (owner_user_id,create_time,job_id),
    KEY idx_skill_job_draft (draft_id,job_id),
    KEY idx_skill_job_wait (status,wait_until,job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Job';

CREATE TABLE IF NOT EXISTS t_skill_artifact (
    artifact_id BIGINT NOT NULL COMMENT '不可变文件快照标识',
    owner_user_id BIGINT NOT NULL COMMENT '快照所属账号',
    source_type VARCHAR(16) NOT NULL DEFAULT 'ZIP' COMMENT '服务端获取来源ZIP或GITHUB',
    source_json JSON NULL COMMENT '不可变来源快照，旧ZIP为空',
    archive_key VARCHAR(512) NOT NULL COMMENT '私有归档对象Key',
    archive_sha256 CHAR(64) NOT NULL COMMENT '下载ZIP字节SHA256',
    content_sha256 CHAR(64) NOT NULL COMMENT '规范化路径与文件摘要的内容摘要',
    archive_bytes BIGINT NOT NULL COMMENT '下载包字节数',
    unpacked_bytes BIGINT NOT NULL COMMENT '实际展开文件总字节数',
    file_count INT NOT NULL COMMENT '实际文件数量',
    skill_markdown MEDIUMTEXT NOT NULL COMMENT '同快照内的SKILL.md原文',
    manifest_json MEDIUMTEXT NOT NULL COMMENT '有界不可变文件清单与检查摘要',
    status VARCHAR(24) NOT NULL COMMENT 'READY、DELETE_PENDING或DELETED',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (artifact_id),
    KEY idx_skill_artifact_cleanup (status,update_time,artifact_id),
    KEY idx_skill_artifact_owner (owner_user_id,artifact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Artifact';

CREATE TABLE IF NOT EXISTS t_skill_github_source (
    job_id BIGINT NOT NULL COMMENT '所属导入任务，一对一',
    fetched_at DATETIME(3) NULL COMMENT '实际源包成功获取时间，历史未知为空',
    request_json JSON NULL COMMENT '规范请求，最多8KiB',
    source_options_json JSON NULL COMMENT '最多20个引用解析选项，32KiB',
    confirmed_source_json JSON NULL COMMENT '用户确认的完整SHA和目录，8KiB',
    tree_key VARCHAR(255) NULL COMMENT '私有tree快照对象Key',
    tree_sha256 CHAR(64) NULL COMMENT 'tree实际字节SHA256',
    scan_digest CHAR(64) NULL COMMENT '固定来源和扫描版本摘要',
    candidates_json JSON NULL COMMENT '最多100个候选，256KiB',
    selected_candidate_id VARCHAR(64) NULL COMMENT '当前所选候选标识',
    validation_issues_json JSON NULL COMMENT '最多20项安全问题，64KiB',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间UTC',
    update_time DATETIME(3) NOT NULL COMMENT '修改时间UTC',
    PRIMARY KEY (job_id),
    KEY idx_skill_github_tree_key (tree_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='GitHub导入私人阶段快照';

CREATE TABLE IF NOT EXISTS t_skill_file (
    file_id BIGINT NOT NULL COMMENT '快照文件索引标识',
    artifact_id BIGINT NOT NULL COMMENT '所属不可变快照',
    relative_path VARCHAR(1024) NOT NULL COMMENT '快照内规范化相对路径',
    path_hash CHAR(64) NOT NULL COMMENT '完整相对路径摘要',
    sha256 CHAR(64) NOT NULL COMMENT '文件字节摘要',
    size_bytes BIGINT NOT NULL COMMENT '文件字节数',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (file_id),
    UNIQUE KEY uk_skill_file_path (artifact_id,path_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场File';

CREATE TABLE IF NOT EXISTS t_skill_submission (
    submission_id BIGINT NOT NULL COMMENT '提交冻结快照标识',
    skill_id BIGINT NOT NULL COMMENT '所属Skill',
    draft_id BIGINT NOT NULL COMMENT '来源草稿',
    draft_revision BIGINT NULL COMMENT '正式提交实际消费的编辑修订，旧事实未知为空',
    submitted_by BIGINT NOT NULL COMMENT '可信提交账号',
    display_revision_id BIGINT NOT NULL COMMENT '冻结展示修订',
    artifact_id BIGINT NOT NULL COMMENT '冻结制品',
    version_label VARCHAR(64) NOT NULL COMMENT '冻结版本号',
    version_id BIGINT NOT NULL COMMENT '发布版本标识',
    status VARCHAR(24) NOT NULL COMMENT '已完成发布为APPROVED',
    snapshot_hash CHAR(64) NOT NULL COMMENT '审批绑定的请求快照摘要',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (submission_id),
    UNIQUE KEY uk_skill_submission_revision (draft_id,draft_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Submission';

CREATE TABLE IF NOT EXISTS t_skill_approval (
    approval_id BIGINT NOT NULL COMMENT '审批单据标识',
    submission_id BIGINT NOT NULL COMMENT '一对一冻结提交',
    status VARCHAR(24) NOT NULL COMMENT '事务内PENDING后APPROVED',
    decision_source VARCHAR(24) NOT NULL COMMENT '当前LOCAL_AUTO决定来源',
    policy_version VARCHAR(32) NOT NULL COMMENT '自动决定策略版本',
    actor_type VARCHAR(16) NOT NULL COMMENT '当前SYSTEM，不冒充人工审核',
    request_snapshot_hash CHAR(64) NOT NULL COMMENT '批准所对应的快照摘要',
    reason_code VARCHAR(64) NOT NULL COMMENT '系统自动通过原因',
    decided_at DATETIME(3) NULL COMMENT '审批决定时间',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_skill_approval_submission (submission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Approval';

CREATE TABLE IF NOT EXISTS t_skill_version (
    version_id BIGINT NOT NULL COMMENT '不可变已批准版本标识',
    skill_id BIGINT NOT NULL COMMENT '所属Skill',
    version_label VARCHAR(64) NOT NULL COMMENT '平台SemVer且不可覆盖',
    version_type VARCHAR(16) NOT NULL COMMENT 'DRAFT私人草稿或RELEASE正式版',
    release_number INT NOT NULL COMMENT '正式发布轮次，从1开始',
    draft_number INT NOT NULL COMMENT '草稿序号，正式为0',
    sequence_number BIGINT NOT NULL COMMENT '同Skill成功发布顺序',
    display_revision_id BIGINT NOT NULL COMMENT '当时沿用的基础信息修订',
    source_draft_version_id BIGINT NULL COMMENT '转正采用的草稿节点',
    diff_base_version_id BIGINT NULL COMMENT '固定比较基准，首版为空',
    added_count INT NULL COMMENT '新增文件数，旧快照不可恢复时为空',
    modified_count INT NULL COMMENT '修改文件数，旧快照不可恢复时为空',
    deleted_count INT NULL COMMENT '删除文件数，旧快照不可恢复时为空',
    published_by BIGINT NOT NULL COMMENT '实际发布账号',
    publish_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '长期发布UUID，旧事实未知为空',
    publish_request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '固定发布请求摘要',
    artifact_id BIGINT NOT NULL COMMENT '不可变制品',
    approved_submission_id BIGINT NULL COMMENT '批准并完成发布的提交',
    status VARCHAR(24) NOT NULL COMMENT 'AVAILABLE或BLOCKED',
    release_notes VARCHAR(2000) NOT NULL COMMENT '首版更新说明',
    declarations_json TEXT NOT NULL COMMENT '冻结的许可来源依赖声明',
    published_at DATETIME(3) NOT NULL COMMENT '批准发布时间',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (version_id),
    UNIQUE KEY uk_skill_version_number (skill_id,release_number,draft_number),
    UNIQUE KEY uk_skill_version_sequence (skill_id,sequence_number),
    UNIQUE KEY uk_skill_version_publish (published_by,publish_key),
    CONSTRAINT ck_skill_version_kind CHECK (release_number>0 AND sequence_number>0 AND
      ((version_type='DRAFT' AND draft_number>0 AND approved_submission_id IS NULL) OR
       (version_type='RELEASE' AND draft_number=0 AND approved_submission_id IS NOT NULL))),
    UNIQUE KEY uk_skill_version_submission (approved_submission_id),
    KEY idx_skill_version_artifact (artifact_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Version';

CREATE TABLE IF NOT EXISTS t_skill_command (
    command_id BIGINT NOT NULL COMMENT '幂等命令回执标识',
    subject_scope VARCHAR(64) NOT NULL COMMENT '账号主体作用域',
    command_type VARCHAR(32) NOT NULL COMMENT '用例命令类型',
    idempotency_key VARCHAR(64) NOT NULL COMMENT '客户端UUID幂等键',
    request_hash CHAR(64) NOT NULL COMMENT '规范化请求摘要',
    resource_id BIGINT NOT NULL COMMENT '原操作结果资源',
    response_json TEXT NOT NULL COMMENT '用于原样恢复结果的有界回执',
    expires_at DATETIME(3) NOT NULL COMMENT '短期回执清理期限',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (command_id),
    UNIQUE KEY uk_skill_command (subject_scope,command_type,idempotency_key),
    KEY idx_skill_command_expiry (expires_at,command_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Command';

CREATE TABLE IF NOT EXISTS t_skill_download_grant (
    grant_id BIGINT NOT NULL COMMENT '短效授权记录标识',
    token_hash CHAR(64) NOT NULL COMMENT '仅保存能力凭据散列',
    version_id BIGINT NOT NULL COMMENT '授权的固定版本',
    subject_hash CHAR(64) NOT NULL COMMENT '短效匿名主体散列，仅限流使用',
    expires_at DATETIME(3) NOT NULL COMMENT '60秒授权截止时间',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (grant_id),
    UNIQUE KEY uk_skill_grant_token (token_hash),
    KEY idx_skill_grant_subject (subject_hash,expires_at),
    KEY idx_skill_grant_expiry (expires_at,grant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场DownloadGrant';

CREATE TABLE IF NOT EXISTS t_skill_audit (
    audit_id BIGINT NOT NULL COMMENT '审计事实标识',
    action VARCHAR(32) NOT NULL COMMENT '发布或下架等领域操作',
    actor_id BIGINT NOT NULL COMMENT '可信操作账号',
    target_id BIGINT NOT NULL COMMENT 'Skill或提交标识',
    details_json VARCHAR(2048) NOT NULL COMMENT '无秘密的结果及原因',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (audit_id),
    KEY idx_skill_audit_target (target_id,create_time,audit_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场Audit';

CREATE TABLE IF NOT EXISTS t_skill_account_cleanup (
    user_id BIGINT NOT NULL COMMENT '已注销资源所有者',
    state VARCHAR(32) NOT NULL COMMENT 'RUNNABLE、WAITING_RETENTION_POLICY或COMPLETED',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (user_id),
    KEY idx_skill_cleanup_state (state,update_time,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill广场AccountCleanup';

CREATE TABLE IF NOT EXISTS t_skill_category (
    category_id VARCHAR(32) NOT NULL COMMENT '平台分类标识',
    name VARCHAR(32) NOT NULL COMMENT '分类中文名称',
    enabled TINYINT NOT NULL DEFAULT 1 COMMENT '允许新发布使用',
    sort_order INT NOT NULL COMMENT '展示顺序',
    PRIMARY KEY(category_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill主分类词表';
CREATE TABLE IF NOT EXISTS t_skill_tag (
    tag_id VARCHAR(32) NOT NULL COMMENT '平台标签标识',
    name VARCHAR(32) NOT NULL COMMENT '标签展示名称',
    enabled TINYINT NOT NULL DEFAULT 1 COMMENT '允许新发布使用',
    sort_order INT NOT NULL COMMENT '展示顺序',
    PRIMARY KEY(tag_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill标签词表';
CREATE TABLE IF NOT EXISTS t_skill_revision_tag (
    revision_id BIGINT NOT NULL COMMENT '不可变展示修订',
    tag_id VARCHAR(32) NOT NULL COMMENT '平台标签',
    PRIMARY KEY(revision_id,tag_id),
    KEY idx_skill_tag_revision(tag_id,revision_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='展示修订标签关系';
INSERT IGNORE INTO t_skill_category(category_id,name,sort_order) VALUES
('development','开发工具',1),('productivity','效率提升',2),('research','研究分析',3),('writing','内容创作',4),('other','其他',5);
INSERT IGNORE INTO t_skill_tag(tag_id,name,sort_order) VALUES
('coding','编程',1),('automation','自动化',2),('documentation','文档',3),('data','数据',4),('design','设计',5),('testing','测试',6);

-- Skill评论：独立新增表，不回填或修改现有Skill数据。
CREATE TABLE IF NOT EXISTS t_skill_comment (
    comment_id BIGINT NOT NULL COMMENT '评论稳定标识',
    skill_id BIGINT NOT NULL COMMENT '所属Skill稳定标识',
    author_user_id BIGINT NOT NULL COMMENT '发送者账号',
    root_id BIGINT NOT NULL COMMENT '父评论为0，回复为所属父评论',
    reply_to_comment_id BIGINT NULL COMMENT '实际回复目标，父评论为空',
    content VARCHAR(4000) NOT NULL COMMENT '纯文本正文，应用限制1000码点',
    like_count BIGINT NOT NULL DEFAULT 0 COMMENT '反应事实派生的点赞数',
    reply_count BIGINT NOT NULL DEFAULT 0 COMMENT '父评论下有效后代数',
    del_flag TINYINT NOT NULL DEFAULT 0 COMMENT '0正常，1软删除',
    thread_visible TINYINT GENERATED ALWAYS AS
        (root_id=0 AND (del_flag=0 OR reply_count>0)) STORED COMMENT '根楼层可见性，仅派生索引用',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变更时间，UTC',
    PRIMARY KEY (comment_id),
    KEY idx_skill_comment_hot (skill_id,thread_visible,like_count DESC,create_time DESC,comment_id DESC),
    KEY idx_skill_comment_new (skill_id,thread_visible,create_time DESC,comment_id DESC),
    KEY idx_skill_comment_reply (skill_id,root_id,del_flag,create_time,comment_id),
    CONSTRAINT chk_skill_comment_counts CHECK (like_count>=0 AND reply_count>=0),
    CONSTRAINT chk_skill_comment_deleted CHECK (del_flag IN (0,1)),
    CONSTRAINT chk_skill_comment_shape CHECK
        ((root_id=0 AND reply_to_comment_id IS NULL) OR
         (root_id>0 AND reply_to_comment_id IS NOT NULL AND reply_count=0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Skill评论及事务派生计数';

CREATE TABLE IF NOT EXISTS t_skill_comment_reaction (
    id BIGINT NOT NULL COMMENT '反应关系标识',
    comment_id BIGINT NOT NULL COMMENT '目标评论',
    user_id BIGINT NOT NULL COMMENT '执行反应的账号',
    reaction VARCHAR(8) NOT NULL COMMENT 'LIKE或DISLIKE，取消删除关系',
    create_time DATETIME(3) NOT NULL COMMENT '首次建立时间，UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近变化时间，UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_skill_comment_reaction (comment_id,user_id),
    CONSTRAINT chk_skill_comment_reaction CHECK (reaction IN ('LIKE','DISLIKE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='每用户每评论的当前反应';

-- 成本对账与自助补账
CREATE TABLE IF NOT EXISTS t_cost_reconciliation_scan (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '扫描记录标识',
    state VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '启用标记或扫描轮次状态',
    generation BIGINT NOT NULL DEFAULT 0 COMMENT '零表示只记录影子证据',
    cutoff_at DATETIME(6) NULL COMMENT '本轮到期范围上界，启用标记为空',
    sealed_at DATETIME(6) NULL COMMENT '归属封存时间',
    PRIMARY KEY (id),
    CONSTRAINT ck_reconciliation_scan_state CHECK (
        (state='ACTIVATION' AND generation >= 0 AND cutoff_at IS NULL AND sealed_at IS NULL)
        OR (state IN ('OPEN','CLOSING') AND generation > 0 AND cutoff_at IS NOT NULL AND sealed_at IS NULL)
        OR (state='SEALED' AND generation > 0 AND cutoff_at IS NOT NULL AND sealed_at IS NOT NULL)
    ),
    trigger_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '唯一合法触发身份',
    discovery_deadline_at DATETIME(6) NULL COMMENT '固定发现期限',
    execution_deadline_at DATETIME(6) NULL COMMENT '固定业务执行期限',
    cleanup_deadline_at DATETIME(6) NULL COMMENT '当前控制可靠清理期限',
    producer_token VARCHAR(64) NULL COMMENT '合法发现者令牌',
    producer_lease_until DATETIME(6) NULL COMMENT '发现者租约',
    task_count BIGINT NOT NULL DEFAULT 0 COMMENT '已生成页数',
    production_closed TINYINT NOT NULL DEFAULT 0 COMMENT '生产已冻结',
    discovery_complete TINYINT NOT NULL DEFAULT 0 COMMENT '候选发现完整',
    completion_reason VARCHAR(16) NULL COMMENT 'COMPLETE/PARTIAL/FAILED',
    control_sequence BIGINT NOT NULL DEFAULT 0 COMMENT '唯一控制链序号',
    control_recovery_required TINYINT NOT NULL DEFAULT 0 COMMENT '控制需合法触发恢复',
    notification_recovery_required TINYINT NOT NULL DEFAULT 0 COMMENT '通知需恢复',
    notification_epoch BIGINT NOT NULL DEFAULT 0 COMMENT '通知恢复版本',
    notification_deadline_at DATETIME(6) NULL COMMENT '封存时固定的通知可靠期限',
    last_error VARCHAR(256) NULL COMMENT '控制失败摘要',
    guard_slot TINYINT GENERATED ALWAYS AS (
        CASE WHEN state='ACTIVATION' THEN 1 WHEN state='OPEN' THEN 2 ELSE NULL END
    ) STORED COMMENT '只限制一个OPEN，CLOSING允许并行排空',
    UNIQUE KEY uk_reconciliation_scan_guard (guard_slot),
    UNIQUE KEY uk_reconciliation_scan_trigger (trigger_key),
    KEY idx_reconciliation_scan_recovery (state,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='成本对账启用标记和发现轮次';

INSERT INTO t_cost_reconciliation_scan (state, generation) VALUES ('ACTIVATION', 0)
ON DUPLICATE KEY UPDATE id=id;

CREATE TABLE IF NOT EXISTS t_cost_reconciliation_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '物理尝试标识',
    request_id VARCHAR(64) NOT NULL COMMENT '原调用标识',
    attempt_no INT NOT NULL COMMENT '调用内物理尝试序号',
    service_id BIGINT NOT NULL COMMENT '实际参与的模型标识',
    provider VARCHAR(64) NOT NULL COMMENT '供应商',
    operation VARCHAR(40) NOT NULL COMMENT '上游操作',
    pricing_json VARCHAR(2048) NOT NULL COMMENT '请求开始时的价格快照',
    outcome VARCHAR(24) NOT NULL COMMENT '发送意图或已证明的执行结果',
    usage_json VARCHAR(512) NULL COMMENT '校验后的分类用量',
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_attempt (request_id, attempt_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='请求物理尝试证据';

CREATE TABLE IF NOT EXISTS t_cost_reconciliation_batch (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '租户扫描批次',
    scan_id BIGINT NOT NULL COMMENT '首次发现轮次',
    tenant_id BIGINT NOT NULL COMMENT '案件所属租户',
    code CHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '区分大小写的登录后定位码',
    notified_at DATETIME(6) NULL COMMENT '租户通知事件提交时间',
    recipients_json LONGTEXT NULL COMMENT '固定收件组、加密联系方式和模板渲染输入',
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_batch_tenant (scan_id, tenant_id),
    UNIQUE KEY uk_reconciliation_batch_code (code),
    KEY idx_reconciliation_batch_notify (notified_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='单轮按租户归档的补账批次';

CREATE TABLE IF NOT EXISTS t_cost_reconciliation_case (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '对账案件标识',
    batch_id BIGINT NOT NULL COMMENT '首次发现所属批次',
    tenant_id BIGINT NOT NULL COMMENT '原调用租户',
    request_id VARCHAR(64) NOT NULL COMMENT '原调用标识',
    event_id VARCHAR(64) NOT NULL COMMENT '原调用的用量事件标识',
    api_key_id BIGINT NULL COMMENT '原调用 Key，Playground 为空',
    source VARCHAR(16) NOT NULL COMMENT '原调用来源',
    request_started_at DATETIME(6) NOT NULL COMMENT '原调用开始时间，决定账务周期',
    attempt_id BIGINT NULL COMMENT '计费证据指向的物理尝试',
    user_id BIGINT NOT NULL COMMENT '原调用用户',
    state VARCHAR(24) NOT NULL COMMENT 'PENDING、RESOLVED 或 REVIEW',
    reason VARCHAR(40) NOT NULL COMMENT '发现差异的原因',
    version BIGINT NOT NULL DEFAULT 0 COMMENT '当前案件版本',
    estimated_cost_fen DECIMAL(38,18) NULL COMMENT '按次的待确认估计',
    review_required TINYINT NOT NULL DEFAULT 0 COMMENT '迟到权威证据与已生效结论冲突',
    resolved_at DATETIME(6) NULL COMMENT '案件结案时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_case_request (tenant_id, request_id),
    UNIQUE KEY uk_reconciliation_case_event (event_id),
    KEY idx_reconciliation_case_batch (batch_id, state, id),
    KEY idx_reconciliation_case_period (tenant_id, request_started_at, id),
    KEY idx_reconciliation_case_personal (user_id, request_started_at, id),
    KEY idx_reconciliation_case_reporting (source, request_started_at, id),
    automatic_deadline_at DATETIME(6) NULL COMMENT '当前AUTO版本业务截止',
    KEY idx_case_automatic (state,tenant_id,automatic_deadline_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='对账差异及当前状态';

CREATE TABLE IF NOT EXISTS t_cost_reconciliation_adjustment (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '更正事实标识',
    case_id BIGINT NOT NULL COMMENT '原对账案件',
    attempt_id BIGINT NOT NULL COMMENT '该版本确认的物理尝试',
    service_id BIGINT NOT NULL COMMENT '该物理尝试的实际计费模型',
    operation VARCHAR(40) NOT NULL COMMENT '该物理尝试的上游操作',
    version BIGINT NOT NULL COMMENT '生效案件版本',
    submission_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '本次幂等提交标识',
    fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '规范化提交摘要',
    actor_id BIGINT NULL COMMENT '空表示系统自动处理',
    cost_status VARCHAR(24) NOT NULL COMMENT '更正后费用状态',
    cost_fen DECIMAL(38,18) NULL COMMENT '按原价计算的确认费用',
    usage_json VARCHAR(512) NULL COMMENT '确认的分类用量',
    created_at DATETIME(6) NOT NULL COMMENT '更正事实创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_adjustment_version (case_id, version),
    UNIQUE KEY uk_reconciliation_adjustment_submission (case_id, submission_key),
    CONSTRAINT ck_reconciliation_adjustment_version CHECK (version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='不可变费用更正事实';


CREATE TABLE IF NOT EXISTS t_cost_reconciliation_task (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '页清单主键',
    task_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '稳定任务及WORK事件身份',
    scan_id BIGINT NOT NULL COMMENT '原运行',
    page_sequence BIGINT NOT NULL COMMENT '运行内唯一页序号',
    tenant_id BIGINT NOT NULL COMMENT '唯一业务租户',
    operation VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'CLASSIFY_REQUESTS/EXPIRE_AUTOMATIC_CASES',
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '规范成员摘要',
    item_count INT NOT NULL COMMENT '本页成员数',
    execution_deadline_at DATETIME(6) NOT NULL COMMENT '不可变执行截止',
    cursor_at DATETIME(6) NULL COMMENT '最后成员的租约或案件截止，空表示NULL租约流',
    cursor_id BIGINT NOT NULL COMMENT '最后成员业务主键',
    outcome VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'PENDING/DONE/FAILED/EXPIRED',
    reason VARCHAR(256) NULL COMMENT '终态原因',
    created_at DATETIME(6) NOT NULL COMMENT '原子生成时刻',
    finished_at DATETIME(6) NULL COMMENT '不可逆终态时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_task_id (task_id),
    UNIQUE KEY uk_reconciliation_task_sequence (scan_id,page_sequence),
    KEY idx_reconciliation_task_cursor (scan_id,tenant_id,operation,page_sequence),
    KEY idx_reconciliation_task_outcome (scan_id,outcome,id),
    CONSTRAINT ck_reconciliation_task_members CHECK (item_count BETWEEN 1 AND 100 AND page_sequence>=0),
    CONSTRAINT ck_reconciliation_task_operation CHECK (operation IN ('CLASSIFY_REQUESTS','EXPIRE_AUTOMATIC_CASES')),
    CONSTRAINT ck_reconciliation_task_outcome CHECK (
        (outcome='PENDING' AND finished_at IS NULL)
        OR (outcome IN ('DONE','FAILED','EXPIRED') AND finished_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='生成页清单与终态屏障，不认领业务工作';

-- 私人收藏不初始化默认夹，不回填源内容；回滚应用时保留这两张表。
CREATE TABLE IF NOT EXISTS t_skill_favorite_folder (
    folder_id BIGINT NOT NULL COMMENT '自定义收藏夹标识',
    user_id BIGINT NOT NULL COMMENT '个人账号归属',
    name VARCHAR(80) NOT NULL COMMENT '规范展示名称',
    name_key VARCHAR(80) COLLATE utf8mb4_bin NOT NULL COMMENT 'NFC小写唯一键',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近改名时间UTC',
    PRIMARY KEY (folder_id),
    UNIQUE KEY uk_fav_folder_user_name (user_id,name_key),
    KEY idx_fav_folder_user (user_id,create_time,folder_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人自定义收藏夹';

CREATE TABLE IF NOT EXISTS t_skill_favorite (
    favorite_id BIGINT NOT NULL COMMENT '收藏关系标识',
    user_id BIGINT NOT NULL COMMENT '个人账号归属',
    skill_id BIGINT NOT NULL COMMENT '稳定Skill标识',
    folder_id BIGINT NOT NULL COMMENT '归属夹，0为默认',
    saved_at DATETIME(3) NOT NULL COMMENT '原始收藏时间UTC',
    create_time DATETIME(3) NOT NULL COMMENT '创建时间UTC',
    update_time DATETIME(3) NOT NULL COMMENT '最近整理时间UTC',
    PRIMARY KEY (favorite_id),
    UNIQUE KEY uk_fav_user_skill (user_id,skill_id),
    KEY idx_fav_user_saved (user_id,saved_at,favorite_id),
    KEY idx_fav_folder_saved (user_id,folder_id,saved_at,favorite_id),
    CONSTRAINT ck_fav_folder_nonnegative CHECK (folder_id >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='个人Skill收藏关系';

-- Verse SaaS 支付订单、回调事件幂等审计与租户套餐履约幂等账本
CREATE TABLE IF NOT EXISTS `t_billing_order` (
    `id`                    BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `order_no`              VARCHAR(32)  NOT NULL COMMENT '商户业务唯一订单号（作为渠道 out_trade_no）',
    `tenant_id`             BIGINT       NOT NULL COMMENT '所属团队租户业务ID',
    `operator_id`           BIGINT       NOT NULL COMMENT '发起支付的管理员用户ID',
    `client_request_id`     VARCHAR(64)  NOT NULL COMMENT '客户端幂等请求标识',
    `order_type`            VARCHAR(16)  NOT NULL COMMENT '订单类型：UPGRADE / RENEW',
    `order_source`          VARCHAR(24)  NOT NULL DEFAULT 'MANUAL' COMMENT '订单来源：MANUAL / AUTO_RENEW_INITIAL / AUTO_RENEW_CYCLE',
    `subscription_no`       VARCHAR(32)  DEFAULT NULL COMMENT '关联自动续费订阅号',
    `cycle_seq`             INT          DEFAULT NULL COMMENT '关联订阅周期序号（首单=1，自动续费=2+）',
    `from_plan_tier`        VARCHAR(20)  NOT NULL COMMENT '下单时租户原套餐快照',
    `target_plan_tier`      VARCHAR(20)  NOT NULL COMMENT '目标购买套餐等级：STANDARD / PREMIUM',
    `billing_cycle`         VARCHAR(16)  NOT NULL COMMENT '计费周期：MONTHLY / YEARLY',
    `expected_plan_version` BIGINT       NOT NULL COMMENT '下单时租户套餐并发版本快照',
    `provider`              VARCHAR(24)  NOT NULL COMMENT '支付供应商：ALIPAY / STRIPE',
    `currency`              VARCHAR(8)   NOT NULL COMMENT 'ISO-4217 货币编码：CNY / USD',
    `amount_minor`          BIGINT       NOT NULL COMMENT '应付金额（最小货币单位整数，如分/美分）',
    `original_amount_minor` BIGINT       DEFAULT NULL COMMENT '折前原价（最小货币单位整数，历史行 NULL 等价于 amount_minor）',
    `discount_code`         VARCHAR(32)  DEFAULT NULL COMMENT '命中的优惠码（如 AUTO_RENEW_FIRST_MONTH_88）',
    `paid_amount_minor`     BIGINT       DEFAULT NULL COMMENT '渠道回传实付金额（最小货币单位整数）',
    `status`                VARCHAR(24)  NOT NULL COMMENT '订单状态：INIT/PENDING/PAID/FULFILLED/CANCELED/EXPIRED/FAILED/REFUND_REQUIRED/REFUNDING/REFUNDED',
    `active_tenant_id`      BIGINT GENERATED ALWAYS AS (IF(`status` IN ('INIT', 'PENDING'), `tenant_id`, NULL)) STORED COMMENT '活跃未终态订单租户唯一约束生成列',
    `settled_cycle_key`     VARCHAR(48) GENERATED ALWAYS AS (
        IF(`subscription_no` IS NOT NULL AND `cycle_seq` IS NOT NULL AND `status` IN ('PAID', 'FULFILLED'),
           CONCAT(`subscription_no`, '#', `cycle_seq`), NULL)
    ) VIRTUAL COMMENT '单订阅单周期严禁双结算唯一生成列',
    `provider_session_id`   VARCHAR(128) DEFAULT NULL COMMENT '渠道预下单或收银台会话ID',
    `provider_trade_no`     VARCHAR(128) DEFAULT NULL COMMENT '渠道支付成交流水号（空白统一存 NULL）',
    `provider_invoice_id`   VARCHAR(128) DEFAULT NULL COMMENT '渠道发票ID（Stripe in_xxx，幂等防重复生单）',
    `checkout_type`         VARCHAR(24)  DEFAULT NULL COMMENT '收银交互类型：REDIRECT_URL / QR_CODE',
    `checkout_payload`      TEXT         DEFAULT NULL COMMENT '收银台拉起载荷（进入终态后置 NULL）',
    `expires_at`            DATETIME     NOT NULL COMMENT '订单支付截止时间（上海时间）',
    `paid_at`               DATETIME     DEFAULT NULL COMMENT '渠道支付成功时间（上海时间）',
    `fulfilled_at`          DATETIME     DEFAULT NULL COMMENT '租户套餐履约完成时间（上海时间）',
    `closed_at`             DATETIME     DEFAULT NULL COMMENT '取消、过期或失败关单时间（上海时间）',
    `failure_code`          VARCHAR(64)  DEFAULT NULL COMMENT '失败或需人工退款原因码',
    `retry_count`           INT          NOT NULL DEFAULT 0 COMMENT '补偿重试次数',
    `next_retry_at`         DATETIME     DEFAULT NULL COMMENT '下次允许补偿重试时间（指数退避，终态置 NULL）',
    `version`               BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `create_time`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_no` (`order_no`),
    UNIQUE KEY `uk_tenant_client_req` (`tenant_id`, `client_request_id`),
    UNIQUE KEY `uk_provider_trade_no` (`provider`, `provider_trade_no`),
    UNIQUE KEY `uk_provider_invoice` (`provider`, `provider_invoice_id`),
    UNIQUE KEY `uk_active_tenant` (`active_tenant_id`),
    UNIQUE KEY `uk_sub_cycle_settled` (`settled_cycle_key`),
    KEY `idx_tenant_create_id` (`tenant_id`, `create_time`, `id`),
    KEY `idx_status_retry` (`status`, `next_retry_at`, `id`),
    KEY `idx_provider_session` (`provider`, `provider_session_id`),
    KEY `idx_subscription_cycle` (`subscription_no`, `cycle_seq`, `id`),
    KEY `idx_tenant_status_source` (`tenant_id`, `status`, `order_source`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户套餐支付订单表（财务审计主表，禁删）';

CREATE TABLE IF NOT EXISTS `t_billing_webhook_event` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `provider`          VARCHAR(24)   NOT NULL COMMENT '支付供应商编码',
    `provider_event_id` VARCHAR(128)  NOT NULL COMMENT '渠道唯一事件ID（如 notify_id / evt_xxx）',
    `event_type`        VARCHAR(64)   NOT NULL COMMENT '渠道事件类型',
    `order_no`          VARCHAR(32)   DEFAULT NULL COMMENT '关联本地商户订单号',
    `provider_trade_no` VARCHAR(128)  DEFAULT NULL COMMENT '事件携带的渠道成交流水号',
    `process_status`    VARCHAR(24)   NOT NULL COMMENT '事件处理状态：RECEIVED / PROCESSED / IGNORED / FAILED',
    `payload_digest`    CHAR(64)      NOT NULL COMMENT '原始回调报文 SHA-256 摘要',
    `summary_json`      VARCHAR(1024) DEFAULT NULL COMMENT '脱敏后的核心业务字段摘要 JSON',
    `error_message`     VARCHAR(255)  DEFAULT NULL COMMENT '处理失败摘要原因',
    `processed_at`      DATETIME      DEFAULT NULL COMMENT '事件完成处理时间',
    `create_time`       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '接收时间',
    `update_time`       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_provider_event` (`provider`, `provider_event_id`),
    KEY `idx_order_no` (`order_no`),
    KEY `idx_status_create_id` (`process_status`, `create_time`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='支付异步回调验签事件幂等审计表';

CREATE TABLE IF NOT EXISTS `t_tenant_plan_fulfillment` (
    `id`                   BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `order_no`             VARCHAR(32) NOT NULL COMMENT '关联支付订单号（严格单次履约唯一键）',
    `status`               VARCHAR(24) NOT NULL DEFAULT 'FULFILLED' COMMENT '履约记录状态：FULFILLED / ABORTED_FOR_REFUND',
    `tenant_id`            BIGINT      NOT NULL COMMENT '目标团队租户业务ID',
    `operator_id`          BIGINT      NOT NULL COMMENT '发起支付的管理员用户ID',
    `order_type`           VARCHAR(16) NOT NULL COMMENT '履约类型：UPGRADE / RENEW',
    `from_plan_tier`       VARCHAR(20) NOT NULL COMMENT '履约前租户生效套餐',
    `target_plan_tier`     VARCHAR(20) NOT NULL COMMENT '履约后目标套餐',
    `billing_cycle`        VARCHAR(16) NOT NULL COMMENT '计费周期：MONTHLY / YEARLY',
    `previous_expire_at`   DATETIME    DEFAULT NULL COMMENT '履约前套餐到期时间',
    `new_expire_at`        DATETIME    DEFAULT NULL COMMENT '履约后新套餐到期时间（仅 FULFILLED 有值）',
    `applied_plan_version` BIGINT      DEFAULT NULL COMMENT '本次履约写入后的租户套餐版本号（仅 FULFILLED 有值）',
    `create_time`          DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '履约完成时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_no` (`order_no`),
    KEY `idx_tenant_create` (`tenant_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户套餐付费履约幂等账本表';

CREATE TABLE IF NOT EXISTS `t_billing_refund` (
    `id`                       BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `refund_no`                VARCHAR(32)  NOT NULL COMMENT '系统唯一退款单号（作为渠道幂等键 out_request_no / Idempotency-Key）',
    `order_no`                 VARCHAR(32)  NOT NULL COMMENT '关联商户支付订单号',
    `tenant_id`                BIGINT       NOT NULL COMMENT '所属团队租户业务ID',
    `provider`                 VARCHAR(24)  NOT NULL COMMENT '支付供应商：ALIPAY / STRIPE',
    `target_provider_trade_no` VARCHAR(128) NOT NULL COMMENT '目标退款的渠道支付成交流水号',
    `provider_refund_no`       VARCHAR(128) DEFAULT NULL COMMENT '渠道返回的退款流水号（部分渠道常规交易可为空）',
    `currency`                 VARCHAR(8)   NOT NULL COMMENT 'ISO-4217 货币编码：CNY / USD',
    `refund_amount_minor`      BIGINT       NOT NULL COMMENT '原路退款金额（最小货币单位整数，严格取渠道实付金额）',
    `reason_code`              VARCHAR(64)  NOT NULL COMMENT '触发退款原因码（如 LATE_PAID_AFTER_CLOSED）',
    `status`                   VARCHAR(24)  NOT NULL COMMENT '退款状态：PENDING / PROCESSING / SUCCEEDED / MANUAL_REQUIRED',
    `failure_code`             VARCHAR(64)  DEFAULT NULL COMMENT '渠道拒绝或人工介入原因码',
    `failure_message`          VARCHAR(255) DEFAULT NULL COMMENT '脱敏失败摘要',
    `retry_count`              INT          NOT NULL DEFAULT 0 COMMENT '自动退款尝试次数（TX-R1 抢占即递增）',
    `next_retry_at`            DATETIME     DEFAULT NULL COMMENT '下次允许抢占/重试时间（60s 租约或指数退避，终态置 NULL）',
    `refunded_at`              DATETIME     DEFAULT NULL COMMENT '渠道确认退款完成时间（上海时间）',
    `version`                  BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `create_time`              DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`              DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_refund_no` (`refund_no`),
    UNIQUE KEY `uk_provider_trade_refund` (`provider`, `target_provider_trade_no`),
    KEY `idx_order_no_id` (`order_no`, `id`),
    KEY `idx_status_retry` (`status`, `next_retry_at`, `id`),
    CONSTRAINT `ck_billing_refund_amount_positive` CHECK (`refund_amount_minor` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='支付异常/迟到付款自动原路退款审计表（财务账本，禁删）';

CREATE TABLE IF NOT EXISTS `t_billing_subscription` (
    `id`                          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `subscription_no`             VARCHAR(32)  NOT NULL COMMENT '系统唯一订阅号（SUB...，作为渠道 external_agreement_no）',
    `tenant_id`                   BIGINT       NOT NULL COMMENT '所属团队租户业务ID',
    `subscriber_user_id`          BIGINT       NOT NULL COMMENT '签约管理员用户ID（用于卡片隔离与离职/注销自动解绑）',
    `provider`                    VARCHAR(24)  NOT NULL COMMENT '支付供应商：ALIPAY / STRIPE',
    `currency`                    VARCHAR(8)   NOT NULL COMMENT 'ISO-4217 货币编码：CNY / USD',
    `plan_tier`                   VARCHAR(20)  NOT NULL COMMENT '订阅套餐等级：STANDARD / PREMIUM',
    `billing_cycle`               VARCHAR(16)  NOT NULL DEFAULT 'MONTHLY' COMMENT '计费周期（当前固定 MONTHLY）',
    `recurring_amount_minor`      BIGINT       NOT NULL COMMENT '常规月付原价（最小货币单位整数）',
    `first_month_discounted`      TINYINT      NOT NULL DEFAULT 0 COMMENT '首月是否享受88折：0=否, 1=是',
    `status`                      VARCHAR(32)  NOT NULL COMMENT 'PENDING_SIGN/ACTIVE/PAST_DUE/CANCELED_AT_PERIOD_END/REPLACED/EXPIRED/SIGN_FAILED',
    `active_tenant_id`            BIGINT GENERATED ALWAYS AS (IF(`status` IN ('ACTIVE', 'PAST_DUE'), `tenant_id`, NULL)) VIRTUAL COMMENT '单租户单活订阅唯一约束生成列',
    `provider_customer_id`        VARCHAR(128) DEFAULT NULL COMMENT '渠道客户ID（Stripe cus_xxx，严格按 tenant+subscriber 隔离；支付宝 open_id/user_id）',
    `provider_subscription_id`    VARCHAR(128) DEFAULT NULL COMMENT '渠道协议/订阅ID（Stripe sub_xxx / 支付宝 agreement_no）',
    `provider_latest_invoice_id`  VARCHAR(128) DEFAULT NULL COMMENT 'Stripe 当前未付 Open Invoice ID（用于12h重试与核验）',
    `billing_anchor_day`          TINYINT      NOT NULL COMMENT '锚定扣款日（Stripe 1-31；支付宝 1-28，29-31锚定为1）',
    `cycle_seq`                   INT          NOT NULL DEFAULT 1 COMMENT '当前已生效计费周期序号（首月=1，次月自动续费=2，递增）',
    `current_period_start`        DATETIME     DEFAULT NULL COMMENT '当前计费周期开始时间（上海时间）',
    `current_period_end`          DATETIME     DEFAULT NULL COMMENT '当前计费周期结束时间（上海时间）',
    `next_billing_at`             DATETIME     DEFAULT NULL COMMENT '下次计划扣款时刻（ACTIVE 非空，上海时间）',
    `next_notice_stage`           VARCHAR(16)  DEFAULT NULL COMMENT '下一待发提醒阶段：T7 / T3 / NULL',
    `next_notice_at`              DATETIME     DEFAULT NULL COMMENT '下一提醒触发时刻（固定北京时间 10:00）',
    `grace_until`                 DATETIME     DEFAULT NULL COMMENT 'PAST_DUE 3天宽限期硬截止时刻（首次失败+72h，EXPIRED 保留供通知渲染）',
    `renewal_attempt_count`       INT          NOT NULL DEFAULT 0 COMMENT '当前周期已执行扣款尝试次数（0..6）',
    `next_retry_at`               DATETIME     DEFAULT NULL COMMENT '下次支付宝到点扣款 / 12h 失败重试 / PENDING_SIGN 对账扫描时间',
    `cancel_source`               VARCHAR(64)  DEFAULT NULL COMMENT '解绑/终止来源编码',
    `canceled_at`                 DATETIME     DEFAULT NULL COMMENT '解绑/终止时间（上海时间）',
    `pending_remote_unbind`       TINYINT      NOT NULL DEFAULT 0 COMMENT '是否待向渠道确认远程解绑：0=否, 1=是',
    `remote_unbind_mode`          VARCHAR(24)  DEFAULT NULL COMMENT '远程解约模式：AT_PERIOD_END / IMMEDIATE',
    `remote_unbind_retry_count`   INT          NOT NULL DEFAULT 0 COMMENT '远程解绑已重试次数',
    `remote_unbind_next_retry_at` DATETIME     DEFAULT NULL COMMENT '下次远程解绑重试时间',
    `remote_unbound_at`           DATETIME     DEFAULT NULL COMMENT '渠道确认解绑完成时间',
    `initial_order_no`            VARCHAR(32)  NOT NULL COMMENT '首月开通关联订单号',
    `version`                     BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `create_time`                 DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`                 DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_subscription_no` (`subscription_no`),
    UNIQUE KEY `uk_active_tenant` (`active_tenant_id`),
    UNIQUE KEY `uk_provider_sub` (`provider`, `provider_subscription_id`),
    UNIQUE KEY `uk_initial_order` (`initial_order_no`),
    KEY `idx_tenant_create` (`tenant_id`, `create_time`, `id`),
    KEY `idx_tenant_subscriber_provider` (`tenant_id`, `subscriber_user_id`, `provider`, `id`),
    KEY `idx_subscriber_status` (`subscriber_user_id`, `status`, `id`),
    KEY `idx_status_provider_retry` (`status`, `provider`, `next_retry_at`, `id`),
    KEY `idx_status_next_notice` (`status`, `next_notice_at`, `id`),
    KEY `idx_pending_unbind` (`pending_remote_unbind`, `remote_unbind_next_retry_at`, `id`),
    CONSTRAINT `ck_billing_sub_amount_positive` CHECK (`recurring_amount_minor` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户套餐月付自动续费订阅协议表';

CREATE TABLE IF NOT EXISTS `t_billing_promo_usage` (
    `id`              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `tenant_id`       BIGINT      NOT NULL COMMENT '所属团队租户业务ID',
    `plan_tier`       VARCHAR(20) NOT NULL COMMENT '核销套餐档位：STANDARD / PREMIUM',
    `promo_code`      VARCHAR(32) NOT NULL COMMENT '优惠活动码（AUTO_RENEW_FIRST_MONTH_88）',
    `order_no`        VARCHAR(32) NOT NULL COMMENT '核销关联的首月已履约订单号',
    `subscription_no` VARCHAR(32) NOT NULL COMMENT '核销关联的订阅号',
    `discount_minor`  BIGINT      NOT NULL COMMENT '实际减免金额（最小货币单位整数）',
    `consumed_at`     DATETIME    NOT NULL COMMENT '核销时间（上海时间）',
    `create_time`     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_tier_promo` (`tenant_id`, `plan_tier`, `promo_code`),
    UNIQUE KEY `uk_order_no` (`order_no`),
    CONSTRAINT `ck_billing_promo_discount_positive` CHECK (`discount_minor` > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户自动续费首月优惠资格核销账本表';

CREATE TABLE IF NOT EXISTS `t_billing_subscription_notice` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键（同时拼接紧凑 request_id = bn-{id}）',
    `notice_key`          VARCHAR(96)  NOT NULL COMMENT '业务幂等键（唯一防重发）',
    `subscription_no`     VARCHAR(32)  NOT NULL COMMENT '关联订阅号',
    `tenant_id`           BIGINT       NOT NULL COMMENT '所属团队租户ID',
    `cycle_seq`           INT          NOT NULL COMMENT '关联订阅周期序号',
    `attempt_no`          INT          NOT NULL DEFAULT 0 COMMENT '关联扣款失败尝试序号（非失败预警为0）',
    `notice_type`         VARCHAR(32)  NOT NULL COMMENT 'REMIND_7D / REMIND_3D / PAY_FAILED / SUB_UNBOUND',
    `channel`             VARCHAR(16)  NOT NULL COMMENT 'IN_APP / EMAIL / SMS',
    `recipient_user_id`   BIGINT       NOT NULL DEFAULT 0 COMMENT '收件管理员ID（IN_APP 群发为0）',
    `notification_id`     BIGINT       DEFAULT NULL COMMENT 'IN_APP 预生成雪花通知ID（幂等键）',
    `request_id`          VARCHAR(64)  DEFAULT NULL COMMENT '外发给 Messaging 的紧凑幂等请求号（bn-{id}，合规 [A-Za-z0-9_.-]{1,64}）',
    `billing_date_text`   VARCHAR(16)  DEFAULT NULL COMMENT '展示用扣款日期文本（如 2月1日）',
    `amount_text`         VARCHAR(32)  DEFAULT NULL COMMENT '展示用扣款金额文本（如 ¥299.00 / $42.00）',
    `grace_until_text`    VARCHAR(32)  DEFAULT NULL COMMENT '展示用宽限期截止文本（失败预警 BUSY 退避重发渲染用）',
    `failure_reason_text` VARCHAR(128) DEFAULT NULL COMMENT '脱敏扣款失败原因摘要（失败预警 BUSY 退避重发渲染用）',
    `status`              VARCHAR(24)  NOT NULL COMMENT 'PENDING / ACCEPTED / SKIPPED / FAILED',
    `reason_code`         VARCHAR(64)  DEFAULT NULL COMMENT '跳过或失败原因码',
    `retry_count`         INT          NOT NULL DEFAULT 0 COMMENT '入队失败重试次数',
    `next_retry_at`       DATETIME     DEFAULT NULL COMMENT '下次补偿入队时间',
    `create_time`         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_notice_key` (`notice_key`),
    UNIQUE KEY `uk_request_id` (`request_id`),
    KEY `idx_status_retry` (`status`, `next_retry_at`, `id`),
    KEY `idx_create_time` (`create_time`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='自动续费提醒与预警幂等投递表';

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

-- ============================================
-- 智能模型路由配置表（Phase 1）
-- ============================================
CREATE TABLE IF NOT EXISTS `t_llm_route_policy` (
    `id`                         BIGINT           NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `policy_id`                  BIGINT           NOT NULL COMMENT '策略唯一业务ID（Snowflake）',
    `tenant_id`                  BIGINT           NOT NULL COMMENT '租户业务ID',
    `route_alias`                VARCHAR(48)      NOT NULL DEFAULT 'auto' COMMENT '路由别名：默认 auto 或自定义 auto:<slug>',
    `enabled`                    TINYINT          NOT NULL DEFAULT 1 COMMENT 'route_alias=auto 时为租户智能路由总开关；自定义组时为该组启停开关：0=关闭, 1=启用',
    `default_group_enabled`      TINYINT          NOT NULL DEFAULT 1 COMMENT '默认 auto 组独立启停开关（仅 route_alias=auto 生效，关闭不影响自定义组）',
    `display_name`               VARCHAR(64)      DEFAULT NULL COMMENT '自定义路由组展示名称（默认 auto 组为空）',
    `description`                VARCHAR(255)     DEFAULT NULL COMMENT '自定义路由组描述说明',
    `default_strategy`           VARCHAR(24)      NOT NULL DEFAULT 'BALANCED' COMMENT '默认策略：BALANCED/COST_FIRST/QUALITY_FIRST/LATENCY_FIRST',
    `min_quality_tier`           VARCHAR(24)      DEFAULT NULL COMMENT '最低能力档位保底：NULL=不限 / L2_MODERATE / L3_COMPLEX',
    `weight_capability`          TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义能力权重百分比(0-100)，四项须全空或全非空且和为100',
    `weight_cost`                TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义成本权重百分比(0-100)',
    `weight_latency`             TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义延迟权重百分比(0-100)',
    `weight_availability`        TINYINT UNSIGNED DEFAULT NULL COMMENT '自定义可用性权重百分比(0-100)',
    `session_stickiness_enabled` TINYINT          NOT NULL DEFAULT 1 COMMENT '是否启用多轮会话粘性：0=否, 1=是',
    `stickiness_ttl_seconds`     INT              NOT NULL DEFAULT 1800 COMMENT '会话粘性TTL（秒，范围 60~86400）',
    `max_failover_attempts`      TINYINT UNSIGNED NOT NULL DEFAULT 3 COMMENT '单次请求最多尝试候选数（范围 1~5）',
    `unpriced_model_policy`      VARCHAR(24)      NOT NULL DEFAULT 'MEDIAN_FALLBACK' COMMENT '未定价模型处理：MEDIAN_FALLBACK/PENALIZE',
    `shadow_mode_enabled`        TINYINT          NOT NULL DEFAULT 0 COMMENT '是否开启影子模式：0=否, 1=是（仅 route_alias=auto 可开启）',
    `version`                    BIGINT           NOT NULL DEFAULT 0 COMMENT '乐观锁并发版本号',
    `updated_by`                 BIGINT           DEFAULT NULL COMMENT '最近修改人用户ID',
    `create_time`                DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`                DATETIME(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_route_policy_id` (`policy_id`),
    UNIQUE KEY `uk_route_policy_tenant_alias` (`tenant_id`, `route_alias`),
    KEY `idx_route_policy_shadow` (`shadow_mode_enabled`, `enabled`, `default_group_enabled`, `route_alias`, `tenant_id`),
    CONSTRAINT `ck_route_policy_weights` CHECK (
        (`weight_capability` IS NULL AND `weight_cost` IS NULL AND `weight_latency` IS NULL AND `weight_availability` IS NULL)
        OR (`weight_capability` IS NOT NULL AND `weight_cost` IS NOT NULL AND `weight_latency` IS NOT NULL AND `weight_availability` IS NOT NULL
            AND (`weight_capability` + `weight_cost` + `weight_latency` + `weight_availability`) = 100)
    ),
    CONSTRAINT `ck_route_policy_stickiness_ttl` CHECK (`stickiness_ttl_seconds` BETWEEN 60 AND 86400),
    CONSTRAINT `ck_route_policy_failover` CHECK (`max_failover_attempts` BETWEEN 1 AND 5),
    CONSTRAINT `ck_route_policy_shadow_only_default` CHECK (`route_alias` = 'auto' OR `shadow_mode_enabled` = 0),
    CONSTRAINT `ck_route_policy_min_quality_tier` CHECK (`min_quality_tier` IS NULL OR `min_quality_tier` IN ('L2_MODERATE', 'L3_COMPLEX'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户智能模型路由策略与命名路由组主表';

CREATE TABLE IF NOT EXISTS `t_llm_route_group_model` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `tenant_id`   BIGINT      NOT NULL COMMENT '租户业务ID（与 t_llm_route_policy.tenant_id 一致）',
    `policy_id`   BIGINT      NOT NULL COMMENT '路由组策略业务ID（关联 t_llm_route_policy.policy_id）',
    `service_id`  BIGINT      NOT NULL COMMENT 'LLM服务业务ID（关联 t_llm_service.service_id）',
    `create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_rgm_policy_service` (`policy_id`, `service_id`),
    KEY `idx_rgm_tenant_policy` (`tenant_id`, `policy_id`),
    KEY `idx_rgm_tenant_service` (`tenant_id`, `service_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='自定义命名路由组显式候选模型关联表';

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
