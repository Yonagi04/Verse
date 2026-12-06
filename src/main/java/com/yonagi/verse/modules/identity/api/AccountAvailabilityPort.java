package com.yonagi.verse.modules.identity.api;

/**
 * 账号可用性与显示名跨模块查询端口，禁止外部域直连用户实体或隐私表。
 */
public interface AccountAvailabilityPort {

    /** 查询活跃账号显示名，账号不存在或已注销返回 {@code null}。 */
    String readActiveDisplayName(Long userId);

    /** 实时判断账号是否正常且未注销。 */
    boolean isAccountActive(Long userId);

    /** 在调用方事务内对活跃账号加共享锁，阻止检查后发生并发注销。 */
    boolean lockActiveAccount(Long userId);

    /** 在调用方事务内对活跃账号加排他锁，用于按账号串行创建首次资源。 */
    boolean lockActiveAccountExclusively(Long userId);
}
