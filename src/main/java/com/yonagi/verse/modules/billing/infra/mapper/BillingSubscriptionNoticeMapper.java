package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingSubscriptionNoticeDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 自动续费提醒与预警幂等投递表持久化 Mapper。
 */
@Mapper
public interface BillingSubscriptionNoticeMapper extends BaseMapper<BillingSubscriptionNoticeDO> {

    /** 显式列清单。 */
    String COLUMNS = "id, notice_key, subscription_no, tenant_id, cycle_seq, attempt_no, notice_type, channel, "
            + "recipient_user_id, notification_id, request_id, billing_date_text, amount_text, grace_until_text, "
            + "failure_reason_text, status, reason_code, retry_count, next_retry_at, create_time, update_time";

    /** 按业务幂等键查询通知记录。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription_notice WHERE notice_key = #{noticeKey} LIMIT 1")
    BillingSubscriptionNoticeDO selectByNoticeKey(@Param("noticeKey") String noticeKey);

    /** 按外发紧凑 request_id 查询通知记录（供 MessageSendEligibility 发前实时复核）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription_notice WHERE request_id = #{requestId} LIMIT 1")
    BillingSubscriptionNoticeDO selectByRequestId(@Param("requestId") String requestId);

    /** 扫描到期重试的 PENDING 通知（走 idx_status_retry）。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_subscription_notice "
            + "WHERE status = 'PENDING' AND next_retry_at <= #{now} "
            + "ORDER BY next_retry_at ASC, id ASC LIMIT #{limit}")
    List<BillingSubscriptionNoticeDO> selectDuePending(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /** 回写紧凑 request_id（bn-{id}，紧接 insert 后执行）。 */
    @Update("UPDATE t_billing_subscription_notice SET request_id = #{requestId} WHERE id = #{id} AND request_id IS NULL")
    int updateRequestId(@Param("id") Long id, @Param("requestId") String requestId);

    /** 更新投递状态为终态（ACCEPTED / SKIPPED / FAILED，强守卫仅允许从 PENDING 推进）。 */
    @Update("UPDATE t_billing_subscription_notice SET status = #{status}, reason_code = #{reasonCode}, "
            + "next_retry_at = NULL WHERE id = #{id} AND status = 'PENDING'")
    int markFinished(@Param("id") Long id, @Param("status") String status, @Param("reasonCode") String reasonCode);

    /** 入队遇 BUSY 或短暂异常时退避排期重试（不修改 request_id）。 */
    @Update("UPDATE t_billing_subscription_notice SET retry_count = retry_count + 1, "
            + "reason_code = #{reasonCode}, next_retry_at = #{nextRetryAt} WHERE id = #{id} AND status = 'PENDING'")
    int scheduleRetry(@Param("id") Long id,
                      @Param("reasonCode") String reasonCode,
                      @Param("nextRetryAt") LocalDateTime nextRetryAt);

    /** 按截止时间批量扫描超过保留期的终态通知 ID（走 idx_create_time）。 */
    @Select("SELECT id FROM t_billing_subscription_notice "
            + "WHERE create_time < #{cutoff} AND status IN ('ACCEPTED', 'SKIPPED', 'FAILED') "
            + "ORDER BY create_time ASC, id ASC LIMIT #{limit}")
    List<Long> selectExpiredTerminalIds(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    /** 按主键批删过期历史通知。 */
    @Delete("<script>DELETE FROM t_billing_subscription_notice WHERE id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int deleteByIds(@Param("ids") List<Long> ids);
}
