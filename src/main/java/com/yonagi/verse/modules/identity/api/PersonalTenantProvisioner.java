package com.yonagi.verse.modules.identity.api;

/**
 * 新用户注册时在同事务中初始化个人租户的端口，由租户域实现。
 */
public interface PersonalTenantProvisioner {

    /** 创建个人租户并返回新建租户 ID。 */
    Long createPersonalTenant(Long userId, String tenantName);
}
