-- Verse 租户套餐月付自动续费与付费套餐到期自动降级增量迁移（L3）

-- 1. 团队租户月付自动续费订阅协议主表（财务协议事实表，禁删）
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

-- 2. 自动续费首月88折核销账本表（每团队租户每档位限1次，禁删）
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

-- 3. 自动续费提醒与扣款失败预警幂等投递表（终态保留180天后定期批删）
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

-- 4. t_billing_order 增量扩展（兼容历史手工单；拆分为 VIRTUAL 列定义与二级索引两段 DDL 以支持 MySQL 8 INPLACE）
ALTER TABLE `t_billing_order`
    ADD COLUMN `order_source`          VARCHAR(24)  NOT NULL DEFAULT 'MANUAL' COMMENT '订单来源：MANUAL / AUTO_RENEW_INITIAL / AUTO_RENEW_CYCLE' AFTER `order_type`,
    ADD COLUMN `subscription_no`       VARCHAR(32)  DEFAULT NULL COMMENT '关联自动续费订阅号' AFTER `order_source`,
    ADD COLUMN `cycle_seq`             INT          DEFAULT NULL COMMENT '关联订阅周期序号（首单=1，自动续费=2+）' AFTER `subscription_no`,
    ADD COLUMN `original_amount_minor` BIGINT       DEFAULT NULL COMMENT '折前原价（最小货币单位整数，历史行 NULL 等价于 amount_minor）' AFTER `amount_minor`,
    ADD COLUMN `discount_code`         VARCHAR(32)  DEFAULT NULL COMMENT '命中的优惠码（如 AUTO_RENEW_FIRST_MONTH_88）' AFTER `original_amount_minor`,
    ADD COLUMN `provider_invoice_id`   VARCHAR(128) DEFAULT NULL COMMENT '渠道发票ID（Stripe in_xxx，幂等防重复生单）' AFTER `provider_trade_no`,
    ADD COLUMN `settled_cycle_key`     VARCHAR(48) GENERATED ALWAYS AS (
        IF(`subscription_no` IS NOT NULL AND `cycle_seq` IS NOT NULL AND `status` IN ('PAID', 'FULFILLED'),
           CONCAT(`subscription_no`, '#', `cycle_seq`), NULL)
    ) VIRTUAL COMMENT '单订阅单周期严禁双结算唯一生成列' AFTER `active_tenant_id`;

ALTER TABLE `t_billing_order`
    ADD UNIQUE KEY `uk_provider_invoice` (`provider`, `provider_invoice_id`),
    ADD UNIQUE KEY `uk_sub_cycle_settled` (`settled_cycle_key`),
    ADD KEY `idx_subscription_cycle` (`subscription_no`, `cycle_seq`, `id`),
    ADD KEY `idx_tenant_status_source` (`tenant_id`, `status`, `order_source`);

-- 5. t_tenant 增量扩展（自动续费宽限期与无饥饿到期降级索引；VIRTUAL 生成列 + 独立建索引支持 MySQL 8 INPLACE）
ALTER TABLE `t_tenant`
    ADD COLUMN `plan_grace_until` DATETIME DEFAULT NULL COMMENT '自动续费扣款失败宽限截止时间（上海时间）' AFTER `plan_expire_at`,
    ADD COLUMN `plan_effective_expire_at` DATETIME GENERATED ALWAYS AS (
        IF(`plan_expire_at` IS NULL, NULL,
           IF(`plan_grace_until` IS NOT NULL AND `plan_grace_until` > `plan_expire_at`,
              `plan_grace_until`, `plan_expire_at`))
    ) VIRTUAL COMMENT '有效到期截止时间（含宽限期，免费版及历史空到期行为 NULL 自动退出索引）' AFTER `plan_grace_until`;

ALTER TABLE `t_tenant`
    ADD KEY `idx_tenant_plan_effective_expire` (`type`, `status`, `del_flag`, `plan_effective_expire_at`, `tenant_id`);
