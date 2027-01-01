-- Verse 智能模型路由：自定义命名路由组（Named Route Groups，L2）
-- t_llm_route_policy 体量极小（单租户最多 21 行）；route_alias 32->48 同属 <=255B 元数据扩长，新增列均支持安全平滑迁移。

ALTER TABLE `t_llm_route_policy`
    MODIFY COLUMN `route_alias` VARCHAR(48) NOT NULL DEFAULT 'auto' COMMENT '路由别名：默认 auto 或自定义 auto:<slug>',
    ADD COLUMN `default_group_enabled` TINYINT      NOT NULL DEFAULT 1 COMMENT '默认 auto 组独立启停开关（仅 route_alias=auto 生效，关闭不影响自定义组；enabled 作为租户智能路由总开关）',
    ADD COLUMN `display_name`          VARCHAR(64)  DEFAULT NULL COMMENT '自定义路由组展示名称（默认 auto 组为空）',
    ADD COLUMN `description`           VARCHAR(255) DEFAULT NULL COMMENT '自定义路由组描述说明',
    ADD COLUMN `min_quality_tier`      VARCHAR(24)  DEFAULT NULL COMMENT '最低能力档位保底：NULL=不限 / L2_MODERATE / L3_COMPLEX',
    ADD CONSTRAINT `ck_route_policy_shadow_only_default` CHECK (`route_alias` = 'auto' OR `shadow_mode_enabled` = 0),
    ADD CONSTRAINT `ck_route_policy_min_quality_tier` CHECK (`min_quality_tier` IS NULL OR `min_quality_tier` IN ('L2_MODERATE', 'L3_COMPLEX'));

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
