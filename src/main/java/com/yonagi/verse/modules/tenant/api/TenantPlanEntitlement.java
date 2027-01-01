package com.yonagi.verse.modules.tenant.api;

import java.util.Set;

/**
 * 租户当前生效的不可变权益快照。
 *
 * <p>由 {@link TenantPlanPolicy} 依据租户类型（{@code PERSONAL}/{@code TEAM}）与套餐等级确定性解析，
 * 供各业务模块在零额外查询下执行配额、功能开关、吞吐硬顶、载荷与时间窗口管控。</p>
 *
 * @param planTier                       生效套餐等级
 * @param maxMembers                     活跃成员上限
 * @param maxAdmins                      额外管理员（{@code ADMIN}）人数上限，{@code null} 表示不限
 * @param joinApprovalEnabled            是否允许开启管理员加入审批模式
 * @param maxInviteCodesPerDay           每日邀请码生成上限
 * @param maxNotificationsPerDay         每日租户通知群发上限（0 表示不支持）
 * @param activityRecordingEnabled       是否允许租户动态记录与查询
 * @param activityRetentionDays          租户动态查询窗口天数（0 表示不可查看）
 * @param customLogoEnabled              是否允许上传自定义 Logo
 * @param customBannerEnabled            是否允许上传自定义 Banner
 * @param maxLlmServices                 接入 LLM 服务数量上限
 * @param multimodalEnabled              是否开放多模态与重排能力（IMAGE_GENERATION/TRANSCRIPTION/SPEECH/RERANK）
 * @param maxMediaBytes                  媒体文件上传与输出字节上限（0 表示未开放多模态）
 * @param maxImageJsonBytes              图片生成 JSON 响应字节上限（0 表示未开放多模态）
 * @param openRouterRerankEnabled        是否开放 OpenRouter Rerank 协议
 * @param enterpriseCloudProtocolEnabled 是否开放企业云协议（Azure OpenAI / AWS Bedrock）
 * @param fallbackEnabled                是否允许配置并触发备用模型自动降级
 * @param peakPricingEnabled             是否允许配置高峰/低谷分时段定价
 * @param smartRoutingEnabled            是否开放智能模型路由（model=auto）能力
 * @param maxCustomRouteGroups           租户可创建的自定义命名路由组（auto:&lt;slug&gt;）数量上限
 * @param maxApiKeys                     租户活跃 API Key 数量上限
 * @param maxRpm                         租户级 RPM 吞吐硬顶
 * @param maxTpm                         租户级 TPM 吞吐硬顶
 * @param modelRateLimitEnabled          是否允许模型级独立限流
 * @param tenantCostLimitEnabled         是否允许租户级总成本预算硬拦截
 * @param allowedTenantCostPeriods       允许的租户级成本预算周期集合（{@code DAY}/{@code WEEK}/{@code MONTH}）
 * @param externalAlertEnabled           是否允许模型/租户级外部阈值预警
 * @param allowedAlertChannels           允许的成本预警触达渠道（{@code IN_APP}/{@code EMAIL}/{@code SMS}）
 * @param reconciliationEnabled          是否参与自动成本对账批次与案例管理
 * @param reconciliationSmsEnabled       自动对账差异通知是否启用短信（SMS）通道
 * @param reconciliationRetentionDays    对账历史查询保留天数（0 表示不可查看）
 * @param usageMaxRangeDays              用量统计查询跨度与历史回溯上限天数
 * @param usageAllGranularitiesEnabled   是否允许全部统计粒度（关闭时自定义查询仅允许 {@code DAY}）
 * @param usageSummaryExportEnabled      是否允许导出汇总 XLSX（TIMESERIES/BREAKDOWN）
 * @param usageRawExportEnabled          是否允许导出逐请求明细 XLSX（RAW）
 * @param auditEnabled                   是否允许模型调用审计（S3 全量体）写入与查询
 * @param auditRetentionDays             模型调用审计查询窗口天数（0 表示不可查看）
 * @param playgroundMaxLanes             PlayGround 工作台最大并行对比栏位数
 * @param playgroundMaxPresetsPerMember  PlayGround 单成员在当前租户下最大预设数
 * @param playgroundVersionRestoreEnabled 是否允许预设历史版本恢复与分组 Fork
 * @param playgroundRpm                  PlayGround 单模型每分钟调用频率上限
 * @param playgroundRph                  PlayGround 单模型每小时调用频率上限
 */
public record TenantPlanEntitlement(
        TenantPlanTier planTier,
        int maxMembers,
        Integer maxAdmins,
        boolean joinApprovalEnabled,
        int maxInviteCodesPerDay,
        int maxNotificationsPerDay,
        boolean activityRecordingEnabled,
        int activityRetentionDays,
        boolean customLogoEnabled,
        boolean customBannerEnabled,
        int maxLlmServices,
        boolean multimodalEnabled,
        int maxMediaBytes,
        int maxImageJsonBytes,
        boolean openRouterRerankEnabled,
        boolean enterpriseCloudProtocolEnabled,
        boolean fallbackEnabled,
        boolean peakPricingEnabled,
        boolean smartRoutingEnabled,
        int maxCustomRouteGroups,
        int maxApiKeys,
        int maxRpm,
        int maxTpm,
        boolean modelRateLimitEnabled,
        boolean tenantCostLimitEnabled,
        Set<String> allowedTenantCostPeriods,
        boolean externalAlertEnabled,
        Set<String> allowedAlertChannels,
        boolean reconciliationEnabled,
        boolean reconciliationSmsEnabled,
        int reconciliationRetentionDays,
        int usageMaxRangeDays,
        boolean usageAllGranularitiesEnabled,
        boolean usageSummaryExportEnabled,
        boolean usageRawExportEnabled,
        boolean auditEnabled,
        int auditRetentionDays,
        int playgroundMaxLanes,
        int playgroundMaxPresetsPerMember,
        boolean playgroundVersionRestoreEnabled,
        int playgroundRpm,
        int playgroundRph) {

    /**
     * 计算受套餐硬顶封顶后的有效限流值。
     *
     * @param customLimit 租户或对象自定义限流值，{@code null} 或非正数表示未单独设置
     * @param planCap     当前套餐硬顶
     * @return 最终生效限流值（永不超过 {@code planCap}）
     */
    public static int effectiveRateLimit(Integer customLimit, int planCap) {
        if (customLimit == null || customLimit <= 0) {
            return planCap;
        }
        return Math.min(customLimit, planCap);
    }

    /** 校验指定租户成本预算周期（DAY/WEEK/MONTH）在当前方案下是否允许生效。 */
    public boolean isTenantCostPeriodAllowed(String periodType) {
        return tenantCostLimitEnabled
                && periodType != null
                && allowedTenantCostPeriods.contains(periodType);
    }

    /** 校验指定告警渠道（IN_APP/EMAIL/SMS）在当前方案下是否允许投递。 */
    public boolean isAlertChannelAllowed(String channel) {
        return channel != null && allowedAlertChannels.contains(channel);
    }
}
