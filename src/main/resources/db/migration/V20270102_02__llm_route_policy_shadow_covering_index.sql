-- Verse 智能模型路由：重建影子模式租户查询覆盖索引（迭代迁移，不修改已发布 V20270102_01）
-- 背景：
--   1. 原索引 idx_route_policy_shadow(enabled, shadow_mode_enabled, tenant_id) 在引入多路由组（route_alias）
--      与默认 auto 组独立开关（default_group_enabled）后，无法覆盖
--      WHERE enabled = 1 AND default_group_enabled = 1 AND shadow_mode_enabled = 1 AND route_alias = 'auto'
--      ORDER BY tenant_id ASC LIMIT ?（MySQL 8 优化器不会借助 CHECK 约束消除 route_alias = 'auto' 条件）。
--   2. 新索引将高选择性列 shadow_mode_enabled 置于最前，覆盖全部等值过滤列并按 tenant_id 预排序，
--      恢复零回表（Using index）与零 filesort；表体量极小（单租户最多 21 行），MySQL 8.0 InnoDB
--      支持 ALGORITHM=INPLACE, LOCK=NONE 在线重建二级索引。
--   3. 补充说明：前序迁移 V20270102_01 中的 ADD CONSTRAINT ... CHECK (...) 在 MySQL 8.0 会触发
--      ALGORITHM=COPY 短时重建表（因表体量极小仅毫秒级，为保证 Flyway 校验和不可变未回改旧脚本）。
-- 回滚：可将索引改回 (enabled, shadow_mode_enabled, tenant_id)，不影响功能正确性（仅退化为回表过滤）。

ALTER TABLE `t_llm_route_policy`
    DROP INDEX `idx_route_policy_shadow`,
    ADD KEY `idx_route_policy_shadow` (`shadow_mode_enabled`, `enabled`, `default_group_enabled`, `route_alias`, `tenant_id`),
    ALGORITHM=INPLACE,
    LOCK=NONE;
