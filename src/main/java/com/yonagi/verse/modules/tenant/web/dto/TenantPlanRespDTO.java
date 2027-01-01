package com.yonagi.verse.modules.tenant.web.dto;

import lombok.Data;

import java.util.List;

/**
 * 租户方案、实时配额水位、软超限诊断与三档目录响应 DTO。
 */
@Data
public class TenantPlanRespDTO {

    /** 租户业务 ID（字符串防止前端精度丢失）。 */
    private String tenantId;

    /** 租户名称。 */
    private String tenantName;

    /** 租户类型：PERSONAL / TEAM。 */
    private String tenantType;

    /** 当前操作者在租户中的角色。 */
    private String role;

    /** 当前生效套餐等级：FREE / STANDARD / PREMIUM。 */
    private String planTier;

    /** 当前生效套餐中文展示名。 */
    private String planDisplayName;

    /** 租户套餐并发版本号。 */
    private String planVersion;

    /** 套餐最近变更时间（ISO-8601 字符串，可空）。 */
    private String planUpdatedAt;

    /** 套餐到期时间（ISO-8601 字符串，可空；存量直连升级租户可为 null）。 */
    private String planExpireAt;

    /** 自动续费扣款失败宽限截止时间（ISO-8601 字符串，仅宽限期内非空）。 */
    private String planGraceUntil;

    /** 当前租户是否已开启生效中的月付自动续费订阅。 */
    private Boolean autoRenewActive;

    /** 当前操作者是否可执行方案升级。 */
    private Boolean canUpgrade;

    /** 当前操作者是否可执行当前付费方案续费。 */
    private Boolean canRenew;

    /** 当前环境是否已开放真实支付下单收银能力。 */
    private Boolean paymentCheckoutEnabled;

    /** 当前环境是否已开放 Phase 1 免支付直连升级开关。 */
    private Boolean directUpgradeEnabled;

    /** 不可升级原因码：PERSONAL_TENANT / ROLE_NOT_ADMIN / ALREADY_HIGHEST / DIRECT_UPGRADE_DISABLED。 */
    private String upgradeDisabledReason;

    /** 当前生效的完整权益配置。 */
    private EntitlementDTO entitlement;

    /** 当前租户实时资源用量。 */
    private UsageDTO usage;

    /** 降级后超出当前方案配额的软超限清单。 */
    private List<SoftLockedItemDTO> softLockedItems;

    /** 三档方案静态目录（供升级弹窗展示）。 */
    private List<CatalogItemDTO> catalog;

    /** 租户单档位权益明细 DTO。 */
    @Data
    public static class EntitlementDTO {
        /** 活跃成员上限。 */
        private Integer maxMembers;
        /** 额外管理员人数上限，null 表示不限。 */
        private Integer maxAdmins;
        /** 是否支持管理员加入审批。 */
        private Boolean joinApprovalEnabled;
        /** 每日邀请码生成上限。 */
        private Integer maxInviteCodesPerDay;
        /** 每日群发通知上限。 */
        private Integer maxNotificationsPerDay;
        /** 是否支持租户动态记录与查询。 */
        private Boolean activityRecordingEnabled;
        /** 租户动态查询留存天数。 */
        private Integer activityRetentionDays;
        /** 是否支持自定义 Logo 上传。 */
        private Boolean customLogoEnabled;
        /** 是否支持自定义 Banner 上传。 */
        private Boolean customBannerEnabled;
        /** 接入 LLM 服务上限。 */
        private Integer maxLlmServices;
        /** 是否开放多模态与重排能力。 */
        private Boolean multimodalEnabled;
        /** 媒体上传与输出字节上限。 */
        private Integer maxMediaBytes;
        /** 图片 JSON 响应字节上限。 */
        private Integer maxImageJsonBytes;
        /** 是否支持 OpenRouter Rerank 协议。 */
        private Boolean openRouterRerankEnabled;
        /** 是否支持 Azure OpenAI / AWS Bedrock 企业云协议。 */
        private Boolean enterpriseCloudProtocolEnabled;
        /** 是否支持 Fallback 备用模型降级。 */
        private Boolean fallbackEnabled;
        /** 是否支持高峰/低谷分时段定价。 */
        private Boolean peakPricingEnabled;
        /** 是否开放智能模型路由（model=auto）能力。 */
        private Boolean smartRoutingEnabled;
        /** 自定义命名路由组数量上限。 */
        private Integer maxCustomRouteGroups;
        /** 活跃 API Key 上限。 */
        private Integer maxApiKeys;
        /** 租户级 RPM 吞吐硬顶。 */
        private Integer maxRpm;
        /** 租户级 TPM 吞吐硬顶。 */
        private Integer maxTpm;
        /** 是否允许模型级独立限流。 */
        private Boolean modelRateLimitEnabled;
        /** 是否允许租户级总成本预算硬拦截。 */
        private Boolean tenantCostLimitEnabled;
        /** 允许的租户预算周期列表（DAY / WEEK / MONTH）。 */
        private List<String> allowedTenantCostPeriods;
        /** 是否允许外部成本预警。 */
        private Boolean externalAlertEnabled;
        /** 允许的成本预警渠道列表（IN_APP / EMAIL / SMS）。 */
        private List<String> allowedAlertChannels;
        /** 是否开放每日自动成本对账。 */
        private Boolean reconciliationEnabled;
        /** 自动对账差异通知是否支持短信。 */
        private Boolean reconciliationSmsEnabled;
        /** 自动对账历史留存查询天数。 */
        private Integer reconciliationRetentionDays;
        /** 用量统计查询跨度与回溯上限天数。 */
        private Integer usageMaxRangeDays;
        /** 是否支持全部统计粒度。 */
        private Boolean usageAllGranularitiesEnabled;
        /** 是否支持汇总 XLSX 报表导出。 */
        private Boolean usageSummaryExportEnabled;
        /** 是否支持逐请求明细 RAW 报表导出。 */
        private Boolean usageRawExportEnabled;
        /** 是否支持模型调用审计（S3 全量体）。 */
        private Boolean auditEnabled;
        /** 调用审计查询留存天数。 */
        private Integer auditRetentionDays;
        /** PlayGround 最大并行对比栏位数。 */
        private Integer playgroundMaxLanes;
        /** PlayGround 单成员预设上限。 */
        private Integer playgroundMaxPresetsPerMember;
        /** 是否支持预设版本历史恢复与分支 Fork。 */
        private Boolean playgroundVersionRestoreEnabled;
        /** PlayGround 单模型 RPM 上限。 */
        private Integer playgroundRpm;
        /** PlayGround 单模型 RPH 上限。 */
        private Integer playgroundRph;
    }

    /** 当前租户实时资源使用量 DTO。 */
    @Data
    public static class UsageDTO {
        /** 当前活跃成员数。 */
        private Long memberCount;
        /** 当前额外管理员（ADMIN）人数。 */
        private Long adminCount;
        /** 当前接入 LLM 服务总数。 */
        private Long llmServiceCount;
        /** 当前活跃 API Key 总数。 */
        private Long activeApiKeyCount;
        /** 当前用户在当前租户下的 PlayGround 预设数。 */
        private Long playgroundPresetCount;
        /** 当前租户自定义命名路由组总数（不含默认 auto）。 */
        private Long customRouteGroupCount;
    }

    /** 软超限项 DTO。 */
    @Data
    public static class SoftLockedItemDTO {
        /** 资源类型编码：MEMBERS / ADMINS / LLM_SERVICES / API_KEYS / PLAYGROUND_PRESETS / ROUTE_GROUPS。 */
        private String resource;
        /** 资源中文名称。 */
        private String label;
        /** 当前已用数量。 */
        private Long used;
        /** 当前套餐上限。 */
        private Integer limit;
    }

    /** 三档方案目录条目 DTO。 */
    @Data
    public static class CatalogItemDTO {
        /** 套餐等级编码。 */
        private String tier;
        /** 套餐中文名称。 */
        private String displayName;
        /** 方案定位简介。 */
        private String tagline;
        /** 按月参考单价（元/月）。 */
        private Integer monthlyPriceYuan;
        /** 按年折合月单价（元/月）。 */
        private Integer yearlyMonthlyPriceYuan;
        /** 按年参考总价（元/年）。 */
        private Integer yearlyTotalPriceYuan;
        /** 是否推荐档位。 */
        private Boolean recommended;
        /** 该档位权益配置。 */
        private EntitlementDTO entitlement;
    }
}
