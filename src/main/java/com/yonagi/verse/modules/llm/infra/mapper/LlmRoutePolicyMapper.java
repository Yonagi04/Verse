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
     * 通过覆盖索引查询已启用影子模式的租户 ID 列表（仅统计总开关与默认 auto 组同时开启的默认策略行，有界供内存快照刷新使用）。
     *
     * @param limit 返回上限
     * @return 租户业务 ID 列表
     */
    @Select("SELECT tenant_id FROM t_llm_route_policy "
            + "WHERE enabled = 1 AND default_group_enabled = 1 AND shadow_mode_enabled = 1 AND route_alias = 'auto' "
            + "ORDER BY tenant_id ASC LIMIT #{limit}")
    List<Long> selectShadowEnabledTenantIds(@Param("limit") int limit);

    /**
     * 统计指定租户当前已创建的自定义命名路由组数量（不含内置默认 auto 行）。
     *
     * @param tenantId 租户业务 ID
     * @return 自定义路由组总数
     */
    @Select("SELECT COUNT(*) FROM t_llm_route_policy "
            + "WHERE tenant_id = #{tenantId} AND route_alias <> 'auto'")
    long countCustomGroupsByTenant(@Param("tenantId") Long tenantId);
}
