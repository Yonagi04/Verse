package com.yonagi.verse.modules.tenant.infra.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 租户套餐等级相关配置属性。
 */
@Data
@Component
@ConfigurationProperties(prefix = "verse.tenant.plan")
public class TenantPlanProperties {

    /** Phase 1 无支付直连升级开关：dev/test 开启，prod 默认关闭以防未接支付时误放开。 */
    private boolean directUpgradeEnabled;
}
