package com.yonagi.verse.modules.usage.api;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;

/**
 * 个人模型用量与告警共用的账号访问与锁校验端口。
 */
public interface PersonalUsageAccessPort {

    /** 判断个人用量投影采集与 Outbox 开关是否均已开启。 */
    boolean collecting();

    /** 实时读取并校验活跃账号联系方式视图。 */
    UserDirectoryPort.UserContactView read(Long userId);

    /** 在事务内对活跃账号加排他锁并返回联系方式视图。 */
    UserDirectoryPort.UserContactView lock(Long userId);
}
