package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingOrderDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 租户套餐支付订单持久化 Mapper（所有查询均显式列举字段，禁止 {@code SELECT *}）。
 */
@Mapper
public interface BillingOrderMapper extends BaseMapper<BillingOrderDO> {

    /** 订单表显式列清单（排除生成列 active_tenant_id 与 settled_cycle_key）。 */
    String COLUMNS = "id, order_no, tenant_id, operator_id, client_request_id, order_type, order_source, "
            + "subscription_no, cycle_seq, from_plan_tier, target_plan_tier, billing_cycle, expected_plan_version, "
            + "provider, currency, amount_minor, original_amount_minor, discount_code, paid_amount_minor, status, "
            + "provider_session_id, provider_trade_no, provider_invoice_id, checkout_type, checkout_payload, "
            + "expires_at, paid_at, fulfilled_at, closed_at, failure_code, retry_count, next_retry_at, version, "
            + "create_time, update_time";

    /** 按订单号查询订单详情（服务端回调与补偿内部定位用）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order WHERE order_no = #{orderNo} LIMIT 1")
    BillingOrderDO selectByOrderNo(@Param("orderNo") String orderNo);

    /** 按订单号与租户 ID 查询（管理端严格租户隔离查询）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE order_no = #{orderNo} AND tenant_id = #{tenantId} LIMIT 1")
    BillingOrderDO selectByOrderNoAndTenant(@Param("orderNo") String orderNo, @Param("tenantId") Long tenantId);

    /** 按租户与客户端幂等键查询既有订单。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE tenant_id = #{tenantId} AND client_request_id = #{clientRequestId} LIMIT 1")
    BillingOrderDO selectByTenantAndClientRequestId(@Param("tenantId") Long tenantId,
                                                    @Param("clientRequestId") String clientRequestId);

    /** 查询指定租户当前活跃未终态订单（INIT / PENDING）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE active_tenant_id = #{tenantId} LIMIT 1")
    BillingOrderDO selectActiveByTenant(@Param("tenantId") Long tenantId);

    /** 按渠道与会话 ID 查询订单（用于部分渠道事件仅返回 sessionId 时反查）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE provider = #{provider} AND provider_session_id = #{providerSessionId} LIMIT 1")
    BillingOrderDO selectByProviderAndSession(@Param("provider") String provider,
                                              @Param("providerSessionId") String providerSessionId);

    /** 按渠道与渠道发票 ID 定位订单（Stripe invoice.paid 幂等定位，走 uk_provider_invoice）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE provider = #{provider} AND provider_invoice_id = #{providerInvoiceId} LIMIT 1")
    BillingOrderDO selectByProviderAndInvoiceId(@Param("provider") String provider,
                                                @Param("providerInvoiceId") String providerInvoiceId);

    /** 查询指定订阅在指定周期内是否仍有在途订单（INIT / PENDING / PAID，供宽限期终结与降级前守卫，走 idx_subscription_cycle）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE subscription_no = #{subscriptionNo} AND cycle_seq = #{cycleSeq} "
            + "AND status IN ('INIT', 'PENDING', 'PAID') ORDER BY id DESC LIMIT 1")
    BillingOrderDO selectInFlightCycleOrder(@Param("subscriptionNo") String subscriptionNo,
                                            @Param("cycleSeq") int cycleSeq);

    /** 查询指定租户是否存在任意在途自动续费订单（INIT / PENDING / PAID，供到期降级守卫使用）。 */
    @Select("SELECT COUNT(*) FROM t_billing_order "
            + "WHERE tenant_id = #{tenantId} AND order_source IN ('AUTO_RENEW_INITIAL', 'AUTO_RENEW_CYCLE') "
            + "AND status IN ('INIT', 'PENDING', 'PAID')")
    int countInFlightAutoRenewByTenant(@Param("tenantId") Long tenantId);

    /** 补写渠道发票 ID（幂等，仅原值为 NULL 时回写）。 */
    @Update("UPDATE t_billing_order SET provider_invoice_id = #{providerInvoiceId} "
            + "WHERE order_no = #{orderNo} AND provider_invoice_id IS NULL")
    int fillProviderInvoiceIdIfAbsent(@Param("orderNo") String orderNo,
                                      @Param("providerInvoiceId") String providerInvoiceId);

    /** 统计租户订单总数。 */
    @Select("SELECT COUNT(*) FROM t_billing_order WHERE tenant_id = #{tenantId}")
    long countByTenant(@Param("tenantId") Long tenantId);

    /** 分页查询租户订单列表（走 idx_tenant_create_id 倒序扫描，不加载大字段 checkout_payload）。 */
    @Select("SELECT id, order_no, tenant_id, operator_id, client_request_id, order_type, order_source, "
            + "subscription_no, cycle_seq, from_plan_tier, target_plan_tier, billing_cycle, expected_plan_version, "
            + "provider, currency, amount_minor, original_amount_minor, discount_code, paid_amount_minor, status, "
            + "provider_session_id, provider_trade_no, provider_invoice_id, checkout_type, "
            + "expires_at, paid_at, fulfilled_at, closed_at, failure_code, retry_count, next_retry_at, version, "
            + "create_time, update_time "
            + "FROM t_billing_order WHERE tenant_id = #{tenantId} "
            + "ORDER BY create_time DESC, id DESC LIMIT #{offset}, #{limit}")
    List<BillingOrderDO> selectPageByTenant(@Param("tenantId") Long tenantId,
                                            @Param("offset") int offset,
                                            @Param("limit") int limit);

    /** 按状态与下次重试时间有序扫描到期补偿单（走 idx_status_retry，无 OR IS NULL）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_order "
            + "WHERE status = #{status} AND next_retry_at <= #{now} "
            + "ORDER BY next_retry_at ASC, id ASC LIMIT #{limit}")
    List<BillingOrderDO> selectDueForCompensation(@Param("status") String status,
                                                  @Param("now") LocalDateTime now,
                                                  @Param("limit") int limit);

    /** 原子 CAS：INIT -> PENDING，重置重试计数并将下次补偿时间设为订单到期时刻。 */
    @Update("UPDATE t_billing_order SET status = 'PENDING', provider_session_id = #{providerSessionId}, "
            + "checkout_type = #{checkoutType}, checkout_payload = #{checkoutPayload}, "
            + "retry_count = 0, next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = 'INIT' AND version = #{expectedVersion}")
    int casMarkPending(@Param("orderNo") String orderNo,
                       @Param("expectedVersion") Long expectedVersion,
                       @Param("providerSessionId") String providerSessionId,
                       @Param("checkoutType") String checkoutType,
                       @Param("checkoutPayload") String checkoutPayload,
                       @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：INIT / PENDING -> PAID，清空收银台载荷并初始化履约补偿宽限时间。 */
    @Update("UPDATE t_billing_order SET status = 'PAID', provider_trade_no = #{providerTradeNo}, "
            + "paid_amount_minor = #{paidAmountMinor}, paid_at = #{paidAt}, checkout_payload = NULL, "
            + "retry_count = 0, next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casMarkPaid(@Param("orderNo") String orderNo,
                    @Param("expectedStatus") String expectedStatus,
                    @Param("expectedVersion") Long expectedVersion,
                    @Param("providerTradeNo") String providerTradeNo,
                    @Param("paidAmountMinor") Long paidAmountMinor,
                    @Param("paidAt") LocalDateTime paidAt,
                    @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：PAID -> FULFILLED，置空 next_retry_at 结束补偿生命周期。 */
    @Update("UPDATE t_billing_order SET status = 'FULFILLED', fulfilled_at = #{fulfilledAt}, "
            + "next_retry_at = NULL, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = 'PAID' AND version = #{expectedVersion}")
    int casMarkFulfilled(@Param("orderNo") String orderNo,
                         @Param("expectedVersion") Long expectedVersion,
                         @Param("fulfilledAt") LocalDateTime fulfilledAt);

    /** 原子 CAS：INIT / PENDING -> CANCELED / EXPIRED / FAILED（重置 retry_count=0，并按需写入关闭后延迟巡检时间）。 */
    @Update("UPDATE t_billing_order SET status = #{targetStatus}, failure_code = #{failureCode}, "
            + "closed_at = #{closedAt}, checkout_payload = NULL, retry_count = 0, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casMarkClosed(@Param("orderNo") String orderNo,
                      @Param("expectedStatus") String expectedStatus,
                      @Param("expectedVersion") Long expectedVersion,
                      @Param("targetStatus") String targetStatus,
                      @Param("failureCode") String failureCode,
                      @Param("closedAt") LocalDateTime closedAt,
                      @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：清空已关闭订单的延迟迟到付款巡检时间，退出后续补偿扫描。 */
    @Update("UPDATE t_billing_order SET next_retry_at = NULL, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casClearNextRetry(@Param("orderNo") String orderNo,
                          @Param("expectedStatus") String expectedStatus,
                          @Param("expectedVersion") Long expectedVersion);

    /** 原子 CAS：将异常/迟到付款订单推进至 REFUNDING 或 REFUND_REQUIRED（保留原首付流水号不覆盖）。 */
    @Update("UPDATE t_billing_order SET status = #{targetStatus}, failure_code = #{failureCode}, "
            + "provider_trade_no = COALESCE(provider_trade_no, #{providerTradeNo}), "
            + "paid_amount_minor = COALESCE(paid_amount_minor, #{paidAmountMinor}), "
            + "paid_at = COALESCE(paid_at, #{paidAt}), "
            + "checkout_payload = NULL, next_retry_at = NULL, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casMarkRefundState(@Param("orderNo") String orderNo,
                           @Param("expectedStatus") String expectedStatus,
                           @Param("expectedVersion") Long expectedVersion,
                           @Param("targetStatus") String targetStatus,
                           @Param("failureCode") String failureCode,
                           @Param("providerTradeNo") String providerTradeNo,
                           @Param("paidAmountMinor") Long paidAmountMinor,
                           @Param("paidAt") LocalDateTime paidAt);

    /** 原子 CAS：确认渠道退款成功后推进至 REFUNDED（SQL 硬守卫禁止已履约订单转 REFUNDED）。 */
    @Update("UPDATE t_billing_order SET status = 'REFUNDED', next_retry_at = NULL, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status IN ('REFUNDING', 'REFUND_REQUIRED') "
            + "AND fulfilled_at IS NULL")
    int casMarkRefunded(@Param("orderNo") String orderNo);

    /** 原子 CAS：退款转人工介入时同步将 REFUNDING 订单降级为 REFUND_REQUIRED（绝不覆盖已 FULFILLED 订单）。 */
    @Update("UPDATE t_billing_order SET status = 'REFUND_REQUIRED', "
            + "failure_code = COALESCE(#{failureCode}, failure_code), "
            + "next_retry_at = NULL, version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = 'REFUNDING' AND fulfilled_at IS NULL")
    int casMarkRefundRequiredFromRefunding(@Param("orderNo") String orderNo,
                                           @Param("failureCode") String failureCode);

    /** 原子 CAS：补偿重试失败后推进退避时间与重试计数，防止队头饥饿。 */
    @Update("UPDATE t_billing_order SET retry_count = retry_count + 1, next_retry_at = #{nextRetryAt}, "
            + "version = version + 1 "
            + "WHERE order_no = #{orderNo} AND status = #{expectedStatus} AND version = #{expectedVersion}")
    int casScheduleNextRetry(@Param("orderNo") String orderNo,
                             @Param("expectedStatus") String expectedStatus,
                             @Param("expectedVersion") Long expectedVersion,
                             @Param("nextRetryAt") LocalDateTime nextRetryAt);
}
