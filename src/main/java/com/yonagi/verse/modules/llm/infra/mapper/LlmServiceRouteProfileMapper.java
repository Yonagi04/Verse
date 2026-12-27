package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * LLM 模型智能路由能力画像覆写持久层 Mapper。
 */
@Mapper
public interface LlmServiceRouteProfileMapper extends BaseMapper<LlmServiceRouteProfileDO> {

    /**
     * 原子 Upsert 单模型路由画像覆写记录（依赖 {@code uk_route_profile_service} 防并发双插）。
     *
     * @param profile 待写入或更新的画像实体
     * @return 受影响行数
     */
    @Insert("INSERT INTO t_llm_service_route_profile ("
            + "tenant_id, service_id, participate_in_auto, capability_tier, "
            + "general_score, reasoning_score, coding_score, priority_boost, updated_by"
            + ") VALUES ("
            + "#{tenantId}, #{serviceId}, #{participateInAuto}, #{capabilityTier}, "
            + "#{generalScore}, #{reasoningScore}, #{codingScore}, #{priorityBoost}, #{updatedBy}"
            + ") ON DUPLICATE KEY UPDATE "
            + "participate_in_auto = VALUES(participate_in_auto), "
            + "capability_tier = VALUES(capability_tier), "
            + "general_score = VALUES(general_score), "
            + "reasoning_score = VALUES(reasoning_score), "
            + "coding_score = VALUES(coding_score), "
            + "priority_boost = VALUES(priority_boost), "
            + "updated_by = VALUES(updated_by)")
    int upsert(LlmServiceRouteProfileDO profile);
}
