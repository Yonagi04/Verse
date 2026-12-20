package com.yonagi.verse.modules.billing.domain;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;

/**
 * 支付计费域专属错误码（占用空闲段 {@code A0022xx} / {@code B0022xx}）。
 */
public enum BillingErrorCodeEnum implements IErrorCode {

    /** 支付能力未开放。 */
    BILLING_DISABLED("A002200", "当前暂未开放线上支付，请联系平台管理员"),

    /** 所选支付渠道未启用或不可用。 */
    BILLING_PROVIDER_UNAVAILABLE("A002201", "所选支付渠道暂不可用，请更换其他支付方式"),

    /** 同租户存在未终态活跃订单。 */
    BILLING_PENDING_ORDER_EXISTS("A002202", "当前租户已有待支付订单，请先继续完成支付或取消原订单"),

    /** 支付订单不存在（跨租户访问统一返回此错误码，避免泄露存在性）。 */
    BILLING_ORDER_NOT_FOUND("A002203", "支付订单不存在"),

    /** 订单当前状态不允许执行目标操作。 */
    BILLING_ORDER_STATE_INVALID("A002204", "当前订单状态不允许执行该操作，请刷新后重试"),

    /** 续费目标方案与当前生效方案不匹配。 */
    BILLING_RENEW_PLAN_MISMATCH("A002205", "续费目标方案必须与租户当前生效方案一致"),

    /** 支付创建或查单同步过于频繁。 */
    BILLING_RATE_LIMITED("A002206", "支付操作过于频繁，请稍后再试"),

    /** 相同客户端幂等键对应参数不一致。 */
    BILLING_IDEMPOTENCY_CONFLICT("A002207", "请求参数与原幂等订单不一致，请重新发起支付"),

    /** 支付请求参数不合法。 */
    BILLING_INVALID_REQUEST("A002208", "支付请求参数不合法，请检查后重试"),

    /** 仅按月套餐支持开启自动续费。 */
    BILLING_AUTO_RENEW_CYCLE_UNSUPPORTED("A002209", "仅按月计费套餐支持开启自动续费"),

    /** 所选支付渠道暂未开放自动续费。 */
    BILLING_AUTO_RENEW_UNAVAILABLE("A002210", "所选支付渠道暂未开放自动续费，请选择其他支付方式或关闭自动续费"),

    /** 同租户已存在同档位生效中的自动续费订阅。 */
    BILLING_SUBSCRIPTION_ALREADY_ACTIVE("A002211", "当前租户已开启该方案的自动续费，无需重复开通"),

    /** 当前租户暂无生效中的自动续费订阅。 */
    BILLING_SUBSCRIPTION_NOT_FOUND("A002212", "当前租户暂无生效中的自动续费订阅"),

    /** 自动续费生效期间禁止同档手工续费（月付或年付）。 */
    BILLING_MANUAL_RENEW_BLOCKED_BY_AUTO_RENEW("A002213", "当前方案已开启自动续费，如需改为单次续费或年付请先关闭自动续费"),

    /** 仅 Stripe 自动续费原签约本人可打开外部客户门户。 */
    BILLING_PORTAL_UNSUPPORTED("A002214", "仅 Stripe 自动续费的原签约本人可打开外部客户门户管理支付方式"),

    /** 系统正在执行该租户的自动续费扣款，请稍后再试。 */
    BILLING_AUTO_RENEW_IN_PROGRESS("A002215", "系统正在执行当前租户的自动续费扣款，请稍后再试"),

    /** 当前剩余有效期超过 7 天，暂不支持通过同档续费开启自动续费。 */
    BILLING_AUTO_RENEW_RENEW_TOO_EARLY("A002216", "当前方案剩余有效期超过 7 天，为避免提前重复扣款，请在到期前 7 天内再开启续费自动续费"),

    /** 上游支付渠道调用失败或响应异常。 */
    BILLING_GATEWAY_ERROR("B002201", "支付渠道响应异常，请稍后重试"),

    /** 同步支付状态或关单失败。 */
    BILLING_SYNC_FAILED("B002202", "同步支付状态失败，请稍后重试");

    private final String code;
    private final String message;

    BillingErrorCodeEnum(String code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
