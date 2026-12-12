package com.yonagi.verse.common.messaging;

/**
 * 短信验证码原子预留凭证快照，不依赖账号域具体存储实现。
 */
public record VerificationReservation(
        /** 验证码键，包含用户 ID 或手机号哈希。 */ String codeKey,
        /** 本次冷却键。 */ String rateKey,
        /** 请求专属旧状态快照键。 */ String backupKey,
        /** 当前请求所有权键。 */ String ownerKey,
        /** 验证码明文（仅随加密任务持久化，不在日志或 toString 暴露）。 */ String code,
        /** 稳定请求标识。 */ String requestId) {

    @Override
    public String toString() {
        return "VerificationReservation[requestId=" + requestId + "]";
    }
}
