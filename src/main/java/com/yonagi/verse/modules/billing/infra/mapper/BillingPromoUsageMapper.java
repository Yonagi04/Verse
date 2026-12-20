package com.yonagi.verse.modules.billing.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.billing.infra.entity.BillingPromoUsageDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 租户自动续费首月优惠核销账本持久化 Mapper。
 */
@Mapper
public interface BillingPromoUsageMapper extends BaseMapper<BillingPromoUsageDO> {

    /** 显式列清单。 */
    String COLUMNS = "id, tenant_id, plan_tier, promo_code, order_no, subscription_no, discount_minor, "
            + "consumed_at, create_time";

    /** 判断指定租户在指定套餐档位是否已核销过该优惠（走 uk_tenant_tier_promo）。 */
    @Select("SELECT COUNT(*) FROM t_billing_promo_usage "
            + "WHERE tenant_id = #{tenantId} AND plan_tier = #{planTier} AND promo_code = #{promoCode}")
    int countByTenantTierPromo(@Param("tenantId") Long tenantId,
                               @Param("planTier") String planTier,
                               @Param("promoCode") String promoCode);

    /** 查询指定租户已核销指定优惠码的全部套餐档位列表。 */
    @Select("SELECT plan_tier FROM t_billing_promo_usage "
            + "WHERE tenant_id = #{tenantId} AND promo_code = #{promoCode}")
    List<String> selectUsedTiersByTenantAndPromo(@Param("tenantId") Long tenantId,
                                                 @Param("promoCode") String promoCode);
}
