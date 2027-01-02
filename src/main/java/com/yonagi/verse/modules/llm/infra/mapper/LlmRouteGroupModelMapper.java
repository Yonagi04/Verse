package com.yonagi.verse.modules.llm.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.llm.infra.entity.LlmRouteGroupModelDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 自定义命名路由组显式候选模型关联 Mapper。
 */
@Mapper
public interface LlmRouteGroupModelMapper extends BaseMapper<LlmRouteGroupModelDO> {

    /**
     * 批量插入自定义路由组候选成员关联（单次多值写入，降低持锁期间数据库往返）。
     *
     * @param rows 待插入关联列表（调用方须确保非空且已显式填充 {@code createTime}）
     * @return 插入行数
     */
    @Insert({
            "<script>INSERT INTO t_llm_route_group_model(tenant_id, policy_id, service_id, create_time) VALUES ",
            "<foreach collection='rows' item='r' separator=','>",
            "(#{r.tenantId}, #{r.policyId}, #{r.serviceId}, #{r.createTime})",
            "</foreach></script>"
    })
    int insertBatch(@Param("rows") List<LlmRouteGroupModelDO> rows);
}
