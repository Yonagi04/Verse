package com.yonagi.verse.modules.identity.api;

import java.util.List;

/**
 * 账号注销同步参与方 SPI，严格维持 4 阶段锁序以防止 AB-BA 死锁与 TOCTOU 漂移：
 * <ol>
 *     <li>{@link #lockBeforeUserLock(Long)}：在获取用户行锁之前锁定跨领域资源并返回令牌；</li>
 *     <li>（核心注销流程获取安全守卫锁、外部身份锁、邮箱配额锁、用户行锁）；</li>
 *     <li>{@link #listBlockingTeamNames(Long)} 与 {@link #validateAfterUserLock(Long, Object)}：
 *         用户锁后只复核锁范围与交接前置条件，禁止在此阶段新拿租户锁；</li>
 *     <li>{@link #onAccountClosedInTx(Long, Object)}：账号写入注销态后在同一事务内同步停用/冻结本域资源。</li>
 * </ol>
 */
public interface AccountClosureSyncParticipant {

    /** 执行顺序（数值越小越先执行）。 */
    default int order() {
        return 100;
    }

    /** 查询阻止当前账号注销的未交接团队名称列表。 */
    default List<String> listBlockingTeamNames(Long userId) {
        return List.of();
    }

    /** 阶段 1（用户锁之前）：预锁本域相关行并返回令牌供后续阶段复核与停用。 */
    default Object lockBeforeUserLock(Long userId) {
        return null;
    }

    /** 阶段 3（用户锁之后）：复核阶段 1 锁定集合未漂移，禁止在此处补拿新租户锁。 */
    default void validateAfterUserLock(Long userId, Object lockToken) {
    }

    /** 阶段 4（账号已写注销态后、同事务内）：同步清理/冻结本域资源。 */
    default void onAccountClosedInTx(Long userId, Object lockToken) {
    }
}
