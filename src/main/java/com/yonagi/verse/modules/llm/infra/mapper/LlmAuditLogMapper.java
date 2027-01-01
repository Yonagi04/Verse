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

    /** 按智能路由复杂度档位单次扫描聚合已落库审计分布及路由决策耗时统计（最多 5 行，严格走 idx_tenant_time）。 */
    @Select("""
            <script>
            SELECT COALESCE(NULLIF(route_complexity, ''), 'UNKNOWN') AS complexityTier,
                   COUNT(*) AS requestCount,
                   COALESCE(SUM(route_latency_ms), 0) AS latencySumMs,
                   COUNT(route_latency_ms) AS latencySampleCount,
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

    /** 按指定路由别名精确筛选并聚合审计复杂度档位与决策耗时分布。 */
    @Select("""
            <script>
            SELECT COALESCE(NULLIF(route_complexity, ''), 'UNKNOWN') AS complexityTier,
                   COUNT(*) AS requestCount,
                   COALESCE(SUM(route_latency_ms), 0) AS latencySumMs,
                   COUNT(route_latency_ms) AS latencySampleCount,
                   MAX(route_latency_ms) AS maxLatencyMs
            FROM t_llm_audit_log
            WHERE tenant_id = #{tenantId}
              AND source = 'API_KEY'
              AND requested_model = #{routeAlias}
              AND create_time &gt;= #{from}
              AND create_time &lt; #{to}
            <if test="userId != null">AND user_id = #{userId}</if>
            <if test="apiKeyId != null">AND api_key_id = #{apiKeyId}</if>
            <if test="serviceId != null">AND service_id = #{serviceId}</if>
            GROUP BY COALESCE(NULLIF(route_complexity, ''), 'UNKNOWN')
            ORDER BY requestCount DESC, complexityTier ASC
            </script>
            """)
    List<RoutingComplexityRow> selectRoutingAuditComplexityDistributionByAlias(@Param("tenantId") Long tenantId,
                                                                               @Param("userId") Long userId,
                                                                               @Param("apiKeyId") Long apiKeyId,
                                                                               @Param("serviceId") Long serviceId,
                                                                               @Param("routeAlias") String routeAlias,
                                                                               @Param("from") LocalDateTime from,
                                                                               @Param("to") LocalDateTime to);

    /** 路由复杂度档位与决策耗时聚合投影。 */
    @Data
    class RoutingComplexityRow {
        /** 复杂度档位名称。 */
        private String complexityTier;
        /** 命中次数。 */
        private Long requestCount;
        /** 该档位非空路由决策耗时合计（毫秒）。 */
        private Long latencySumMs;
        /** 该档位非空路由决策耗时样本数。 */
        private Long latencySampleCount;
        /** 该档位最大路由决策耗时（毫秒，全空时为 null）。 */
        private Integer maxLatencyMs;
    }
}
