package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 远程解约/取消订阅执行结果。
 */
public record GatewayUnbindResult(
        /** 归一化解约结果。 */ UnbindState state,
        /** 失败原因码（可空）。 */ String failureCode,
        /** 脱敏失败摘要（可空）。 */ String failureMessage) {

    /** 解约执行状态。 */
    public enum UnbindState {
        /** 渠道已确认解绑或取消成功。 */
        CONFIRMED,
        /** 渠道侧已处于解约/取消/不存在态，幂等视为成功。 */
        ALREADY_UNBOUND,
        /** 瞬时网关异常或限流，保留 pending_remote_unbind=1 待定时退避重试。 */
        RETRYABLE_ERROR
    }

    /** 确认成功。 */
    public static GatewayUnbindResult confirmed() {
        return new GatewayUnbindResult(UnbindState.CONFIRMED, null, null);
    }

    /** 渠道已解约幂等成功。 */
    public static GatewayUnbindResult alreadyUnbound() {
        return new GatewayUnbindResult(UnbindState.ALREADY_UNBOUND, null, null);
    }

    /** 瞬时错误需重试。 */
    public static GatewayUnbindResult retryableError(String code, String message) {
        return new GatewayUnbindResult(UnbindState.RETRYABLE_ERROR, code, message);
    }
}
