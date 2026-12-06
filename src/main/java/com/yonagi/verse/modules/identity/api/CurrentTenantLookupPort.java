package com.yonagi.verse.modules.identity.api;

/**
 * 登录会话解析用户当前租户信息的端口，由租户域实现。
 */
public interface CurrentTenantLookupPort {

    /** 解析并验证用户当前可用租户，若无可用租户返回 {@link CurrentTenantSnapshot#empty()}。 */
    CurrentTenantSnapshot resolveCurrentTenant(Long userId);
}
