package com.yonagi.verse.modules.identity.api;

/**
 * 用量投影重建与注销清理共用的投影行锁端口，由用量域实现。
 *
 * <p>必须先于 {@code lockResourceOwner(userId)} 调用，以保证固定全局锁序。</p>
 */
public interface UsageProjectionLockPort {

    /** 锁定统计投影全局行锁；若缺失初始化行则抛出 {@link IllegalStateException}。 */
    void requireProjectionLock();
}
