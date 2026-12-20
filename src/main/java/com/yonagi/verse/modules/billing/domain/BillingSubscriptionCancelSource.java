package com.yonagi.verse.modules.billing.domain;

/**
 * 自动续费订阅解绑或终止原因来源枚举。
 */
public enum BillingSubscriptionCancelSource {

    /** 团队管理员在平台内主动关闭自动续费。 */
    PLATFORM_ADMIN,

    /** 用户在支付方侧（支付宝 App 或 Stripe Customer Portal）自行解绑。 */
    PROVIDER_USER,

    /** 原签约人主动退出该团队租户。 */
    SUBSCRIBER_LEFT,

    /** 原签约人被管理员移出该团队租户。 */
    SUBSCRIBER_REMOVED,

    /** 原签约人被降权为普通成员。 */
    SUBSCRIBER_DEMOTED,

    /** 原签约人注销个人账号。 */
    SUBSCRIBER_ACCOUNT_CLOSED,

    /** 首单付款完成激活时实时复核发现原签约人已失去管理员资格。 */
    SUBSCRIBER_INELIGIBLE_AT_ACTIVATION,

    /** 所属团队租户被停用/关闭。 */
    TENANT_CLOSED,

    /** 租户向上升级至更高套餐档位，原低档订阅自动替换终止。 */
    PLAN_UPGRADED,

    /** 宽限期内管理员完成手工单次续费，替代并终止原失败订阅。 */
    MANUAL_RENEW_REPLACED,

    /** 3 天宽限期满或 6 次扣款尝试均失败，自动终止订阅。 */
    PAYMENT_RETRY_EXHAUSTED,

    /** 付费方案到期降级时强制终止并解绑残留订阅。 */
    PLAN_EXPIRED_DOWNGRADED,

    /** 首单取消、超时、退款或签约后首扣失败。 */
    INITIAL_SIGN_FAILED;

    /** 严格解析取消/解绑来源编码，非法或空值返回 {@code null}。 */
    public static BillingSubscriptionCancelSource fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (BillingSubscriptionCancelSource value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
