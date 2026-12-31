package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * LLM 调用审计索引 Mapper
 *
 * @author Yonagi
 */
@Mapper
public interface LlmAuditLogMapper extends BaseMapper<LlmAuditLogDO> {

    /** 按请求追踪 ID 统计已落库审计行数（供重复消费幂等确认）。 */
    @Select("SELECT COUNT(*) FROM t_llm_audit_log WHERE request_id = #{requestId}")
    long countByRequestId(@Param("requestId") String requestId);

    /** 汇总指定窗口内已落库审计记录的智能路由样本数与决策耗时（严格走 idx_tenant_time）。 */
    @Select("""
            <script>
            SELECT COUNT(*) AS sampleCount,
                   ROUND(AVG(route_latency_ms), 2) AS avgLatencyMs,
                   MAX(route_latency_ms) AS maxLatencyMs
            FROM t_llm_audit_log
            WHERE tenant_id = #{tenantId}
              AND source = 'API_KEY'
              AND requested_model IS NOT NULL
              AND requested_model &lt;&gt; ''
              AND create_time &gt;= #{from}
              AND create_time &lt; #{to}
            <if test="userId != null">AND user_id = #{userId}</if>
            <if test="apiKeyId != null">AND api_key_id = #{apiKeyId}</if>
            <if test="serviceId != null">AND service_id = #{serviceId}</if>
            </script>
            """)
    RoutingAuditSummaryRow selectRoutingAuditSummary(@Param("tenantId") Long tenantId,
                                                     @Param("userId") Long userId,
                                                     @Param("apiKeyId") Long apiKeyId,
                                                     @Param("serviceId") Long serviceId,
                                                     @Param("from") LocalDateTime from,
                                                     @Param("to") LocalDateTime to);

    /** 按智能路由复杂度档位统计已落库审计分布（最多 5 行）。 */
    @Select("""
            <script>
            SELECT COALESCE(NULLIF(route_complexity, ''), 'UNKNOWN') AS complexityTier,
                   COUNT(*) AS requestCount
            FROM t_llm_audit_log
            WHERE tenant_id = #{tenantId}
              AND source = 'API_KEY'
              AND requested_model IS NOT NULL
              AND requested_model &lt;&gt; ''
              AND create_time &gt;= #{from}
              AND create_time &lt; #{to}
            <if test="userId != null">AND user_id = #{userId}</if>
            <if test="apiKeyId != null">AND api_key_id = #{apiKeyId}</if>
            <if test="serviceId != null">AND service_id = #{serviceId}</if>
            GROUP BY COALESCE(NULLIF(route_complexity, ''), 'UNKNOWN')
            ORDER BY requestCount DESC, complexityTier ASC
            </script>
            """)
    List<RoutingComplexityRow> selectRoutingAuditComplexityDistribution(@Param("tenantId") Long tenantId,
                                                                        @Param("userId") Long userId,
                                                                        @Param("apiKeyId") Long apiKeyId,
                                                                        @Param("serviceId") Long serviceId,
                                                                        @Param("from") LocalDateTime from,
                                                                        @Param("to") LocalDateTime to);

    /** 路由审计汇总投影。 */
    @Data
    class RoutingAuditSummaryRow {
        /** 审计样本总数。 */
        private Long sampleCount;
        /** 平均路由决策耗时（毫秒）。 */
        private Double avgLatencyMs;
        /** 最大路由决策耗时（毫秒）。 */
        private Integer maxLatencyMs;
    }

    /** 路由复杂度档位计数投影。 */
    @Data
    class RoutingComplexityRow {
        /** 复杂度档位名称。 */
        private String complexityTier;
        /** 命中次数。 */
        private Long requestCount;
    }
}
