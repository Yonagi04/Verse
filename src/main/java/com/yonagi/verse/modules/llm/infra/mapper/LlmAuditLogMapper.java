package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
}
