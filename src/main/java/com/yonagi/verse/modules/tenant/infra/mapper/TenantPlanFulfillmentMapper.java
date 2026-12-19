package com.yonagi.verse.modules.tenant.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.tenant.infra.entity.TenantPlanFulfillmentDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 租户套餐付费履约幂等账本 Mapper。
 */
@Mapper
public interface TenantPlanFulfillmentMapper extends BaseMapper<TenantPlanFulfillmentDO> {

    /** 按订单号查询既有履约或退款阻断墓碑记录，用于严格单次履约与互斥判定。 */
    @Select("SELECT id, order_no, status, tenant_id, operator_id, order_type, from_plan_tier, target_plan_tier, "
            + "billing_cycle, previous_expire_at, new_expire_at, applied_plan_version, create_time "
            + "FROM t_tenant_plan_fulfillment WHERE order_no = #{orderNo} LIMIT 1")
    TenantPlanFulfillmentDO selectByOrderNo(@Param("orderNo") String orderNo);
}
