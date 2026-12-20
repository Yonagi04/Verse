package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 租户套餐月付自动续费订阅协议持久化 Mapper（显式列清单，严禁 {@code SELECT *}）。
 */
@Mapper
public interface BillingSubscriptionMapper extends BaseMapper<BillingSubscriptionDO> {

    /** 显式列清单（排除生成列 active_tenant_id）。 */
    String COLUMNS = "id, subscription_no, tenant_id, subscriber_user_id, provider, currency, plan_tier, "
            + "billing_cycle, recurring_amount_minor, first_month_discounted, status, provider_customer_id, "
            + "provider_subscription_id, provider_latest_invoice_id, billing_anchor_day, cycle_seq, "
            + "current_period_start, current_period_end, next_billing_at, next_notice_stage, next_notice_at, "
            + "grace_until, renewal_attempt_count, next_retry_at, cancel_source, canceled_at, "
            + "pending_remote_unbind, remote_unbind_mode, remote_unbind_retry_count, "
            + "remote_unbind_next_retry_at, remote_unbound_at, initial_order_no, version, create_time, update_time";

    /** 按订阅号定位订阅记录。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription WHERE subscription_no = #{subscriptionNo} LIMIT 1")
    BillingSubscriptionDO selectBySubscriptionNo(@Param("subscriptionNo") String subscriptionNo);

    /** 按订阅号加行锁定位订阅记录（用于防并发版本推进丢失更新）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription WHERE subscription_no = #{subscriptionNo} LIMIT 1 FOR UPDATE")
    BillingSubscriptionDO selectBySubscriptionNoForUpdate(@Param("subscriptionNo") String subscriptionNo);

    /** 按租户与订阅号加行锁定位（严格租户隔离 + 防并发 CAS 静默丢失）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE subscription_no = #{subscriptionNo} AND tenant_id = #{tenantId} LIMIT 1 FOR UPDATE")
    BillingSubscriptionDO selectBySubscriptionNoAndTenantForUpdate(@Param("subscriptionNo") String subscriptionNo,
                                                                   @Param("tenantId") Long tenantId);

    /** 按租户与订阅号定位（严格租户隔离）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE subscription_no = #{subscriptionNo} AND tenant_id = #{tenantId} LIMIT 1")
    BillingSubscriptionDO selectBySubscriptionNoAndTenant(@Param("subscriptionNo") String subscriptionNo,
                                                          @Param("tenantId") Long tenantId);

    /** 按首月订单号定位订阅记录。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription WHERE initial_order_no = #{initialOrderNo} LIMIT 1")
    BillingSubscriptionDO selectByInitialOrderNo(@Param("initialOrderNo") String initialOrderNo);

    /** 按渠道与渠道协议/订阅 ID 反查订阅（走 uk_provider_sub）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE provider = #{provider} AND provider_subscription_id = #{providerSubscriptionId} LIMIT 1")
    BillingSubscriptionDO selectByProviderSubscriptionId(@Param("provider") String provider,
                                                         @Param("providerSubscriptionId") String providerSubscriptionId);

    /** 查询指定租户当前占用活跃槽位的订阅（ACTIVE / PAST_DUE，走 uk_active_tenant）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription WHERE active_tenant_id = #{tenantId} LIMIT 1")
    BillingSubscriptionDO selectActiveByTenant(@Param("tenantId") Long tenantId);

    /** 查询指定租户最近一条非 SIGN_FAILED 的订阅（供前端展示当前生效或已解绑待到期视图，走 idx_tenant_create）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND status <> 'SIGN_FAILED' "
            + "ORDER BY create_time DESC, id DESC LIMIT 1")
    BillingSubscriptionDO selectLatestVisibleByTenant(@Param("tenantId") Long tenantId);

    /** 按 (tenant, subscriber, provider) 复用同一签约人已建的渠道 Customer ID（严禁跨人复用，走 idx_tenant_subscriber_provider）。 */
    @Select("SELECT provider_customer_id FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND subscriber_user_id = #{subscriberUserId} "
            + "AND provider = #{provider} AND provider_customer_id IS NOT NULL "
            + "ORDER BY id DESC LIMIT 1")
    String selectLatestCustomerIdByTenantAndSubscriber(@Param("tenantId") Long tenantId,
                                                       @Param("subscriberUserId") Long subscriberUserId,
                                                       @Param("provider") String provider);

    /** 查询指定签约人在指定租户内所有生命周期受管订阅（PENDING_SIGN / ACTIVE / PAST_DUE）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND subscriber_user_id = #{subscriberUserId} "
            + "AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC")
    List<BillingSubscriptionDO> selectLifecycleManagedByTenantAndSubscriber(
            @Param("tenantId") Long tenantId,
            @Param("subscriberUserId") Long subscriberUserId);

    /** 查询并锁定指定签约人在指定租户内所有生命周期受管订阅（严格按 id 升序防死锁）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND subscriber_user_id = #{subscriberUserId} "
            + "AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC FOR UPDATE")
    List<BillingSubscriptionDO> selectLifecycleManagedByTenantAndSubscriberForUpdate(
            @Param("tenantId") Long tenantId,
            @Param("subscriberUserId") Long subscriberUserId);

    /** 查询指定签约人在所有租户内生命周期受管订阅（账号注销场景，走 idx_subscriber_status）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE subscriber_user_id = #{subscriberUserId} "
            + "AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC")
    List<BillingSubscriptionDO> selectLifecycleManagedBySubscriber(@Param("subscriberUserId") Long subscriberUserId);

    /** 查询并锁定指定签约人在所有租户内生命周期受管订阅（严格按 id 升序，位于 t_user 锁之后）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE subscriber_user_id = #{subscriberUserId} "
            + "AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC FOR UPDATE")
    List<BillingSubscriptionDO> selectLifecycleManagedBySubscriberForUpdate(@Param("subscriberUserId") Long subscriberUserId);

    /** 查询指定用户因账号注销已冻结的历史订阅（供异步清理器幂等兜底宽限期、远程解约与站内信）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE subscriber_user_id = #{subscriberUserId} AND cancel_source = 'SUBSCRIBER_ACCOUNT_CLOSED' "
            + "ORDER BY id ASC")
    List<BillingSubscriptionDO> selectAccountClosedBySubscriber(@Param("subscriberUserId") Long subscriberUserId);

    /** 查询指定租户所有生命周期受管订阅（租户关闭或升级替换场景）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC")
    List<BillingSubscriptionDO> selectLifecycleManagedByTenant(@Param("tenantId") Long tenantId);

    /** 查询并锁定指定租户所有生命周期受管订阅（严格按 id 升序防死锁）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE tenant_id = #{tenantId} AND status IN ('PENDING_SIGN', 'ACTIVE', 'PAST_DUE') ORDER BY id ASC FOR UPDATE")
    List<BillingSubscriptionDO> selectLifecycleManagedByTenantForUpdate(@Param("tenantId") Long tenantId);

    /** 按 (status, provider) 有界扫描待执行代扣/12h重试/签约对账订阅（走 idx_status_provider_retry，零跨渠道饥饿）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE status = #{status} AND provider = #{provider} AND next_retry_at <= #{now} "
            + "ORDER BY next_retry_at ASC, id ASC LIMIT #{limit}")
    List<BillingSubscriptionDO> selectDueForRetryByProvider(@Param("status") String status,
                                                            @Param("provider") String provider,
                                                            @Param("now") LocalDateTime now,
                                                            @Param("limit") int limit);

    /** 有界扫描到达 T-7 / T-3 提醒时刻的 ACTIVE 订阅（走 idx_status_next_notice，发完推进防饥饿）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE status = 'ACTIVE' AND next_notice_at <= #{now} "
            + "ORDER BY next_notice_at ASC, id ASC LIMIT #{limit}")
    List<BillingSubscriptionDO> selectDueForNotice(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /** 有界扫描待向渠道确认远程解绑的订阅（走 idx_pending_unbind）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription "
            + "WHERE pending_remote_unbind = 1 AND remote_unbind_next_retry_at <= #{now} "
            + "ORDER BY remote_unbind_next_retry_at ASC, id ASC LIMIT #{limit}")
    List<BillingSubscriptionDO> selectDueForRemoteUnbind(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /** 更新 PENDING_SIGN 订阅的渠道客户 ID 与对账时间。 */
    @Update("UPDATE t_billing_subscription SET provider_customer_id = COALESCE(#{providerCustomerId}, provider_customer_id), "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'PENDING_SIGN' AND version = #{expectedVersion}")
    int casRecordPendingCheckout(@Param("subscriptionNo") String subscriptionNo,
                                 @Param("expectedVersion") Long expectedVersion,
                                 @Param("providerCustomerId") String providerCustomerId,
                                 @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 回写渠道协议/订阅 ID 与客户 ID（适用于支付宝 dut_user_sign 回调或 Stripe 首单入账前补全）。 */
    @Update("UPDATE t_billing_subscription SET provider_subscription_id = COALESCE(provider_subscription_id, #{providerSubscriptionId}), "
            + "provider_customer_id = COALESCE(provider_customer_id, #{providerCustomerId}), version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND version = #{expectedVersion}")
    int casBindProviderAgreement(@Param("subscriptionNo") String subscriptionNo,
                                 @Param("expectedVersion") Long expectedVersion,
                                 @Param("providerSubscriptionId") String providerSubscriptionId,
                                 @Param("providerCustomerId") String providerCustomerId);

    /** 原子首次绑定渠道协议 ID（严格要求 provider_subscription_id IS NULL，作为支付宝签约首扣的并发互斥门闩）。 */
    @Update("UPDATE t_billing_subscription SET provider_subscription_id = #{providerSubscriptionId}, "
            + "provider_customer_id = COALESCE(provider_customer_id, #{providerCustomerId}), version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'PENDING_SIGN' "
            + "AND provider_subscription_id IS NULL AND version = #{expectedVersion}")
    int casBindProviderAgreementFirstTime(@Param("subscriptionNo") String subscriptionNo,
                                          @Param("expectedVersion") Long expectedVersion,
                                          @Param("providerSubscriptionId") String providerSubscriptionId,
                                          @Param("providerCustomerId") String providerCustomerId);

    /** 补写 PAST_DUE 订阅缺失的 Stripe 未付发票 ID。 */
    @Update("UPDATE t_billing_subscription SET provider_latest_invoice_id = #{latestInvoiceId}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'PAST_DUE' "
            + "AND provider_latest_invoice_id IS NULL AND version = #{expectedVersion}")
    int casFillLatestInvoiceIdIfAbsent(@Param("subscriptionNo") String subscriptionNo,
                                       @Param("expectedVersion") Long expectedVersion,
                                       @Param("latestInvoiceId") String latestInvoiceId);

    /** 原子 CAS：PENDING_SIGN -> ACTIVE，初始化周期、锚定日、下期扣款日、提醒阶段与支付宝到点扫描时间。 */
    @Update("UPDATE t_billing_subscription SET status = 'ACTIVE', "
            + "provider_subscription_id = COALESCE(#{providerSubscriptionId}, provider_subscription_id), "
            + "provider_customer_id = COALESCE(#{providerCustomerId}, provider_customer_id), "
            + "billing_anchor_day = COALESCE(#{billingAnchorDay}, billing_anchor_day), "
            + "current_period_start = #{periodStart}, current_period_end = #{periodEnd}, "
            + "next_billing_at = #{nextBillingAt}, next_notice_stage = #{nextNoticeStage}, "
            + "next_notice_at = #{nextNoticeAt}, grace_until = NULL, renewal_attempt_count = 0, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'PENDING_SIGN' AND version = #{expectedVersion}")
    int casActivate(@Param("subscriptionNo") String subscriptionNo,
                    @Param("expectedVersion") Long expectedVersion,
                    @Param("providerSubscriptionId") String providerSubscriptionId,
                    @Param("providerCustomerId") String providerCustomerId,
                    @Param("billingAnchorDay") Integer billingAnchorDay,
                    @Param("periodStart") LocalDateTime periodStart,
                    @Param("periodEnd") LocalDateTime periodEnd,
                    @Param("nextBillingAt") LocalDateTime nextBillingAt,
                    @Param("nextNoticeStage") String nextNoticeStage,
                    @Param("nextNoticeAt") LocalDateTime nextNoticeAt,
                    @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：续费成功（ACTIVE 或 PAST_DUE -> ACTIVE），推进周期序号、清空宽限期与未付发票并重建 T-7 提醒计划。 */
    @Update("UPDATE t_billing_subscription SET status = 'ACTIVE', cycle_seq = #{nextCycleSeq}, "
            + "provider_latest_invoice_id = NULL, current_period_start = #{periodStart}, "
            + "current_period_end = #{periodEnd}, next_billing_at = #{nextBillingAt}, "
            + "next_notice_stage = #{nextNoticeStage}, next_notice_at = #{nextNoticeAt}, "
            + "grace_until = NULL, renewal_attempt_count = 0, next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casAdvanceCycle(@Param("subscriptionNo") String subscriptionNo,
                        @Param("expectedStatus") String expectedStatus,
                        @Param("expectedVersion") Long expectedVersion,
                        @Param("nextCycleSeq") int nextCycleSeq,
                        @Param("periodStart") LocalDateTime periodStart,
                        @Param("periodEnd") LocalDateTime periodEnd,
                        @Param("nextBillingAt") LocalDateTime nextBillingAt,
                        @Param("nextNoticeStage") String nextNoticeStage,
                        @Param("nextNoticeAt") LocalDateTime nextNoticeAt,
                        @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：ACTIVE -> PAST_DUE（第 1 次扣款失败进入 72h 宽限期，设下次 12h 重试槽位）。 */
    @Update("UPDATE t_billing_subscription SET status = 'PAST_DUE', "
            + "provider_latest_invoice_id = COALESCE(#{latestInvoiceId}, provider_latest_invoice_id), "
            + "grace_until = #{graceUntil}, renewal_attempt_count = 1, next_retry_at = #{nextRetryAt}, "
            + "next_notice_stage = NULL, next_notice_at = NULL, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'ACTIVE' AND version = #{expectedVersion}")
    int casMarkPastDue(@Param("subscriptionNo") String subscriptionNo,
                       @Param("expectedVersion") Long expectedVersion,
                       @Param("latestInvoiceId") String latestInvoiceId,
                       @Param("graceUntil") LocalDateTime graceUntil,
                       @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：PAST_DUE 抢占下一次 12h 重试（递增尝试次数并推进租约/下次重试时间）。 */
    @Update("UPDATE t_billing_subscription SET renewal_attempt_count = #{nextAttemptCount}, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'PAST_DUE' AND version = #{expectedVersion}")
    int casClaimPastDueRetry(@Param("subscriptionNo") String subscriptionNo,
                             @Param("expectedVersion") Long expectedVersion,
                             @Param("nextAttemptCount") int nextAttemptCount,
                             @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：调整 next_retry_at（用于遇手工单冲突延后 5 分钟、或 Stripe 瞬时异常退回次数并短退避）。 */
    @Update("UPDATE t_billing_subscription SET renewal_attempt_count = #{attemptCount}, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casRescheduleRetry(@Param("subscriptionNo") String subscriptionNo,
                           @Param("expectedStatus") String expectedStatus,
                           @Param("expectedVersion") Long expectedVersion,
                           @Param("attemptCount") int attemptCount,
                           @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：推进 T-7 / T-3 提醒状态（或清空提醒计划），杜绝 LIMIT 队头饥饿。 */
    @Update("UPDATE t_billing_subscription SET next_notice_stage = #{nextStage}, next_notice_at = #{nextNoticeAt}, "
            + "version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = 'ACTIVE' AND version = #{expectedVersion}")
    int casAdvanceNoticeSchedule(@Param("subscriptionNo") String subscriptionNo,
                                 @Param("expectedVersion") Long expectedVersion,
                                 @Param("nextStage") String nextStage,
                                 @Param("nextNoticeAt") LocalDateTime nextNoticeAt);

    /**
     * 原子 CAS：将订阅推进至终止/解绑/替换/签约失败态（保留 {@code grace_until} 供失败预警渲染，清提醒与扣款调度，按需挂起远程解绑）。
     */
    @Update("UPDATE t_billing_subscription SET status = #{targetStatus}, "
            + "provider_subscription_id = COALESCE(#{providerSubscriptionId}, provider_subscription_id), "
            + "cancel_source = #{cancelSource}, canceled_at = COALESCE(canceled_at, #{canceledAt}), "
            + "next_billing_at = NULL, next_notice_stage = NULL, next_notice_at = NULL, next_retry_at = NULL, "
            + "pending_remote_unbind = #{pendingRemoteUnbind}, remote_unbind_mode = #{remoteUnbindMode}, "
            + "remote_unbind_next_retry_at = #{remoteUnbindNextRetryAt}, "
            + "remote_unbound_at = CASE WHEN #{pendingRemoteUnbind} = 0 THEN COALESCE(remote_unbound_at, #{canceledAt}) ELSE remote_unbound_at END, "
            + "version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casTransitionToStopped(@Param("subscriptionNo") String subscriptionNo,
                               @Param("expectedStatus") String expectedStatus,
                               @Param("expectedVersion") Long expectedVersion,
                               @Param("targetStatus") String targetStatus,
                               @Param("providerSubscriptionId") String providerSubscriptionId,
                               @Param("cancelSource") String cancelSource,
                               @Param("canceledAt") LocalDateTime canceledAt,
                               @Param("pendingRemoteUnbind") int pendingRemoteUnbind,
                               @Param("remoteUnbindMode") String remoteUnbindMode,
                               @Param("remoteUnbindNextRetryAt") LocalDateTime remoteUnbindNextRetryAt);

    /** 原子 CAS：对已处于终态但迟到回调携来渠道协议 ID 的订阅挂起立即远程解约（防僵尸协议）。 */
    @Update("UPDATE t_billing_subscription SET provider_subscription_id = COALESCE(provider_subscription_id, #{providerSubscriptionId}), "
            + "pending_remote_unbind = 1, remote_unbind_mode = 'IMMEDIATE', "
            + "remote_unbind_next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND version = #{expectedVersion}")
    int casEnqueueRemoteUnbind(@Param("subscriptionNo") String subscriptionNo,
                               @Param("expectedVersion") Long expectedVersion,
                               @Param("providerSubscriptionId") String providerSubscriptionId,
                               @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：标记渠道远程解绑已确认完成。 */
    @Update("UPDATE t_billing_subscription SET pending_remote_unbind = 0, remote_unbind_next_retry_at = NULL, "
            + "remote_unbound_at = #{unboundAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND pending_remote_unbind = 1 AND version = #{expectedVersion}")
    int casMarkRemoteUnbound(@Param("subscriptionNo") String subscriptionNo,
                             @Param("expectedVersion") Long expectedVersion,
                             @Param("unboundAt") LocalDateTime unboundAt);

    /** 原子 CAS：远程解绑失败退避重试。 */
    @Update("UPDATE t_billing_subscription SET remote_unbind_retry_count = remote_unbind_retry_count + 1, "
            + "remote_unbind_next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE subscription_no = #{subscriptionNo} AND pending_remote_unbind = 1 AND version = #{expectedVersion}")
    int casScheduleRemoteUnbindRetry(@Param("subscriptionNo") String subscriptionNo,
                                     @Param("expectedVersion") Long expectedVersion,
                                     @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：将已解绑且已过有效期的订阅归档为 EXPIRED。 */
    @Update("UPDATE t_billing_subscription SET status = 'EXPIRED', version = version + 1 "
            + "WHERE tenant_id = #{tenantId} AND status = 'CANCELED_AT_PERIOD_END'")
    int markCanceledExpiredByTenant(@Param("tenantId") Long tenantId);
}
