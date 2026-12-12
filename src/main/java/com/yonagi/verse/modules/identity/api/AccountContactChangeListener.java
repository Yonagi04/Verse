package com.yonagi.verse.modules.identity.api;

/**
 * 账号联系方式变更监听器，在资料更新事务内执行（例如取消受影响的告警投递）。
 */
public interface AccountContactChangeListener {

    /** 账号手机号或邮箱发生变化时在当前事务内回调。 */
    void onContactsChanged(Long userId, boolean phoneChanged, boolean emailChanged);
}
