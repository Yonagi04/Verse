package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmRoutePolicyDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 租户智能模型路由策略持久层 Mapper。
 */
@Mapper
public interface LlmRoutePolicyMapper extends BaseMapper<LlmRoutePolicyDO> {

    /**
     * 通过覆盖索引查询已启用影子模式的租户 ID 列表（有界，供内存快照刷新使用）。
     *
     * @param limit 返回上限
     * @return 租户业务 ID 列表
     */
    @Select("SELECT tenant_id FROM t_llm_route_policy "
            + "WHERE enabled = 1 AND shadow_mode_enabled = 1 ORDER BY tenant_id ASC LIMIT #{limit}")
    List<Long> selectShadowEnabledTenantIds(@Param("limit") int limit);
}
