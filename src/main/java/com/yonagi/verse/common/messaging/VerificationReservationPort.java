package com.yonagi.verse.common.messaging;

/**
 * 验证码预留状态核验与回滚端口，隔离通用消息投递器与身份域验证码存储。
 */
public interface VerificationReservationPort {

    /** 核验排队后的预留验证码是否仍然为当前有效所有权。 */
    boolean isCurrent(VerificationReservation reservation);

    /** 在投递明确被拒绝或过期后尝试恢复旧状态快照。 */
    void restore(VerificationReservation reservation);
}
