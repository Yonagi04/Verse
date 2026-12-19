package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingWebhookEventDO;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 支付异步回调事件幂等审计 Mapper。
 */
@Mapper
public interface BillingWebhookEventMapper extends BaseMapper<BillingWebhookEventDO> {

    /** 显式列清单。 */
    String COLUMNS = "id, provider, provider_event_id, event_type, order_no, provider_trade_no, "
            + "process_status, payload_digest, summary_json, error_message, processed_at, create_time, update_time";

    /** 按渠道与唯一事件 ID 查询既有回调事件。 */
    @Select("SELECT " + COLUMNS + " FROM t_billing_webhook_event "
            + "WHERE provider = #{provider} AND provider_event_id = #{providerEventId} LIMIT 1")
    BillingWebhookEventDO selectByProviderAndEventId(@Param("provider") String provider,
                                                     @Param("providerEventId") String providerEventId);

    /** 更新事件处理终态。 */
    @Update("UPDATE t_billing_webhook_event SET process_status = #{processStatus}, "
            + "order_no = COALESCE(order_no, #{orderNo}), "
            + "error_message = #{errorMessage}, processed_at = #{processedAt} "
            + "WHERE id = #{id}")
    int updateProcessStatus(@Param("id") Long id,
                            @Param("processStatus") String processStatus,
                            @Param("orderNo") String orderNo,
                            @Param("errorMessage") String errorMessage,
                            @Param("processedAt") LocalDateTime processedAt);

    /** 按单状态等值索引扫描过期历史事件主键（走 idx_status_create_id，零 filesort）。 */
    @Select("SELECT id FROM t_billing_webhook_event "
            + "WHERE process_status = #{processStatus} AND create_time < #{cutoff} "
            + "ORDER BY create_time ASC, id ASC LIMIT #{limit}")
    List<Long> selectExpiredIdsByStatus(@Param("processStatus") String processStatus,
                                        @Param("cutoff") LocalDateTime cutoff,
                                        @Param("limit") int limit);

    /** 按主键批次物理删除已过期归档的回调事件。 */
    @Delete("<script>DELETE FROM t_billing_webhook_event WHERE id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int deleteByIds(@Param("ids") List<Long> ids);
}
