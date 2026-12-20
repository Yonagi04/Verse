package com.yonagi.verse.modules.tenant.infra.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 租户套餐等级与到期降级相关配置属性。
 */
@Data
@Component
@ConfigurationProperties(prefix = "verse.tenant.plan")
public class TenantPlanProperties {

    /** Phase 1 无支付直连升级开关：dev/test 开启，prod 默认关闭以防未接支付时误放开。 */
    private boolean directUpgradeEnabled;

    /** 是否启用付费团队租户到期自动降级任务。 */
    private boolean expirationEnabled = true;

    /** 到期自动降级扫描固定间隔（毫秒）。 */
    private long expirationFixedDelayMs = 60000L;

    /** 扣款结算缓冲分钟数（超过有效到期时间该缓冲后才执行降级，防与自动扣款首轮竞态）。 */
    private int expirationBufferMinutes = 15;

    /** 单批键集分页扫描租户上限。 */
    private int expirationBatchSize = 50;

    /** 单轮降级扫描最大墙钟时间预算（毫秒）。 */
    private long expirationRunBudgetMs = 12000L;
}
