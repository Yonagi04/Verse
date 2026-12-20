package com.yonagi.verse.modules.tenant.api;

/**
 * 租户生命周期事件向计费订阅域的受控同步钩子（由 {@code billing} 模块实现）。
 *
 * <p>严格遵循全局锁序 {@code t_tenant -> t_user_tenant -> t_user -> t_billing_subscription}：
 * 本端口所有方法均在调用方数据库事务内仅做本地订阅状态冻结与 {@code pending_remote_unbind=1} 登记，
 * 严禁在事务内执行任何远程支付网关 HTTP 调用，远程解约与站内信通知统一在事务提交后执行并具备定时补偿。</p>
 */
public interface TenantSubscriptionLifecyclePort {

    /**
     * 成员退出租户、被移出或被降权为普通成员时触发：若该用户为当前租户活跃/待签约自动续费签约人，
     * 同事务终止订阅并安排远程立即解约与站内信提醒其余有效管理员。
     *
     * @param tenantId   团队租户业务 ID
     * @param userId     退出/被移出/被降权的用户 ID
     * @param reasonCode 原因码：{@code SUBSCRIBER_LEFT} / {@code SUBSCRIBER_REMOVED} / {@code SUBSCRIBER_DEMOTED}
     */
    void onSubscriberAccessRevokedInTx(Long tenantId, Long userId, String reasonCode);

    /**
     * 团队租户停用关闭时触发：同事务终止该租户全部受管订阅并安排远程立即解约。
     *
     * @param tenantId 团队租户业务 ID
     */
    void onTenantClosedInTx(Long tenantId);

    /**
     * 租户通过免支付直连升级提升套餐等级时触发：同事务替换终止低于目标档位的自动续费订阅并安排远程立即解约。
     *
     * @param tenantId   团队租户业务 ID
     * @param targetPlan 升级后的目标套餐等级
     */
    void onPlanDirectlyUpgradedInTx(Long tenantId, TenantPlanTier targetPlan);

    /**
     * 付费租户到期自动降级回免费版时触发：同事务将已解绑待到期的订阅归档为 {@code EXPIRED}。
     *
     * @param tenantId 团队租户业务 ID
     */
    default void onTenantPlanDowngradedInTx(Long tenantId) {
    }
}
