package com.yonagi.verse.modules.billing.domain;

import java.util.Locale;

/**
 * 租户月付自动续费订阅协议状态机枚举。
 */
public enum BillingSubscriptionStatus {

    /** 首单已创建，等待首月支付与渠道代扣协议签约完成。 */
    PENDING_SIGN,

    /** 自动续费生效中（占用同租户单活唯一约束）。 */
    ACTIVE,

    /** 周期扣款失败，处于 3 天（72h）宽限期内每 12 小时重试一次（占用同租户单活唯一约束）。 */
    PAST_DUE,

    /** 已解绑/关闭自动续费（平台或支付方解绑、签约人退出/注销、租户关闭），已付当期权益保留至到期日。 */
    CANCELED_AT_PERIOD_END,

    /** 已被更高档位升级或宽限期手工续费替代，已安排远程立即取消。 */
    REPLACED,

    /** 终态：宽限期重试耗尽终止或解绑后到期结束。 */
    EXPIRED,

    /** 终态：首单取消、超时、退款或签约后首扣失败未激活。 */
    SIGN_FAILED;

    /** 是否属于占用同租户单活唯一约束（{@code uk_active_tenant}）的活跃状态。 */
    public boolean occupiesActiveTenantSlot() {
        return this == ACTIVE || this == PAST_DUE;
    }

    /** 是否属于可被成员退出、注销、租户关闭或升级终止的非终态。 */
    public boolean isLifecycleManaged() {
        return this == PENDING_SIGN || this == ACTIVE || this == PAST_DUE;
    }

    /** 是否已进入不再常规推进的终态。 */
    public boolean isTerminal() {
        return this == CANCELED_AT_PERIOD_END || this == REPLACED || this == EXPIRED || this == SIGN_FAILED;
    }

    /** 严格解析状态码，非法返回 {@code null}。 */
    public static BillingSubscriptionStatus fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (BillingSubscriptionStatus value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        return null;
    }
}
