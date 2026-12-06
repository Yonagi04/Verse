package com.yonagi.verse.modules.identity.api;

/**
 * 新用户注册成功后的欢迎站内通知扩展点，由通知域实现。
 */
public interface UserRegistrationWelcomeNotifier {

    /** 在注册事务内暂存/投递欢迎通知（事务提交后推送）。 */
    void notifyUserRegistered(Long userId, String username, Long personalTenantId);
}
