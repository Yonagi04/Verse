package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingRefundDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 支付异常/迟到付款自动原路退款持久化 Mapper（所有查询显式列举字段，禁止 {@code SELECT *}）。
 */
@Mapper
public interface BillingRefundMapper extends BaseMapper<BillingRefundDO> {

    /** 退款表显式列清单。 */
    String COLUMNS = "id, refund_no, order_no, tenant_id, provider, target_provider_trade_no, provider_refund_no, "
            + "currency, refund_amount_minor, reason_code, status, failure_code, failure_message, retry_count, "
            + "next_retry_at, refunded_at, version, create_time, update_time";

    /** 按主键 ID 查询退款单。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_refund WHERE id = #{id} LIMIT 1")
    BillingRefundDO selectByRefundId(@Param("id") Long id);

    /** 按渠道与目标成交流水号查询既有退款单（走 uk_provider_trade_refund）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_refund "
            + "WHERE provider = #{provider} AND target_provider_trade_no = #{targetProviderTradeNo} LIMIT 1")
    BillingRefundDO selectByProviderAndTradeNo(@Param("provider") String provider,
                                               @Param("targetProviderTradeNo") String targetProviderTradeNo);

    /** 按订单号查询最新一条退款单（走 idx_order_no_id 倒序）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_refund "
            + "WHERE order_no = #{orderNo} ORDER BY id DESC LIMIT 1")
    BillingRefundDO selectLatestByOrderNo(@Param("orderNo") String orderNo);

    /** 批量按订单号列表查询关联退款单（走 idx_order_no_id，倒序供调用方取最新）。 */
    @Select("<script>"
            + "SELECT " + COLUMNS + " FROM t_billing_refund WHERE order_no IN "
            + "<foreach collection='orderNos' item='orderNo' open='(' separator=',' close=')'>"
            + "#{orderNo}"
            + "</foreach>"
            + " ORDER BY id DESC"
            + "</script>")
    List<BillingRefundDO> selectByOrderNos(@Param("orderNos") List<String> orderNos);

    /** 扫描到期待执行或待重试的退款任务（走 idx_status_retry）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_refund "
            + "WHERE status = #{status} AND next_retry_at <= #{now} "
            + "ORDER BY next_retry_at ASC, id ASC LIMIT #{limit}")
    List<BillingRefundDO> selectDueForRetry(@Param("status") String status,
                                            @Param("now") LocalDateTime now,
                                            @Param("limit") int limit);

    /** 原子 CAS 抢占执行权（PENDING -> PROCESSING，递增 retry_count 并写入 60s 安全租约）。 */
    @Update("UPDATE t_billing_refund SET status = 'PROCESSING', retry_count = retry_count + 1, "
            + "next_retry_at = #{leaseUntil}, version = version + 1 "
            + "WHERE id = #{id} AND status = 'PENDING' AND version = #{expectedVersion}")
    int casClaimPending(@Param("id") Long id,
                        @Param("expectedVersion") Long expectedVersion,
                        @Param("leaseUntil") LocalDateTime leaseUntil);

    /** 原子 CAS 续租抢占到期 PROCESSING 退款任务（防止 Redis 降级时多实例并发外呼）。 */
    @Update("UPDATE t_billing_refund SET retry_count = retry_count + 1, "
            + "next_retry_at = #{leaseUntil}, version = version + 1 "
            + "WHERE id = #{id} AND status = 'PROCESSING' AND version = #{expectedVersion} "
            + "AND (next_retry_at IS NULL OR next_retry_at <= #{now})")
    int casClaimExpiredProcessing(@Param("id") Long id,
                                  @Param("expectedVersion") Long expectedVersion,
                                  @Param("now") LocalDateTime now,
                                  @Param("leaseUntil") LocalDateTime leaseUntil);

    /** 原子 CAS：推进退款单至 SUCCEEDED 终态。 */
    @Update("UPDATE t_billing_refund SET status = 'SUCCEEDED', "
            + "provider_refund_no = COALESCE(#{providerRefundNo}, provider_refund_no), "
            + "refunded_at = #{refundedAt}, failure_code = NULL, failure_message = NULL, "
            + "next_retry_at = NULL, version = version + 1 "
            + "WHERE id = #{id} AND status = 'PROCESSING' AND version = #{expectedVersion}")
    int casMarkSucceeded(@Param("id") Long id,
                         @Param("expectedVersion") Long expectedVersion,
                         @Param("providerRefundNo") String providerRefundNo,
                         @Param("refundedAt") LocalDateTime refundedAt);

    /** 原子 CAS：退款仍处理中或遇到瞬时失败，保留 PROCESSING 并推进指数退避下次重试时间。 */
    @Update("UPDATE t_billing_refund SET "
            + "provider_refund_no = COALESCE(#{providerRefundNo}, provider_refund_no), "
            + "failure_code = #{failureCode}, failure_message = #{failureMessage}, "
            + "next_retry_at = #{nextRetryAt}, version = version + 1 "
            + "WHERE id = #{id} AND status = 'PROCESSING' AND version = #{expectedVersion}")
    int casScheduleRetry(@Param("id") Long id,
                         @Param("expectedVersion") Long expectedVersion,
                         @Param("providerRefundNo") String providerRefundNo,
                         @Param("failureCode") String failureCode,
                         @Param("failureMessage") String failureMessage,
                         @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 原子 CAS：推进退款单至 MANUAL_REQUIRED 人工介入终态。 */
    @Update("UPDATE t_billing_refund SET status = 'MANUAL_REQUIRED', "
            + "failure_code = #{failureCode}, failure_message = #{failureMessage}, "
            + "next_retry_at = NULL, version = version + 1 "
            + "WHERE id = #{id} AND status IN ('PENDING', 'PROCESSING') AND version = #{expectedVersion}")
    int casMarkManualRequired(@Param("id") Long id,
                              @Param("expectedVersion") Long expectedVersion,
                              @Param("failureCode") String failureCode,
                              @Param("failureMessage") String failureMessage);
}
