package com.yonagi.verse.modules.identity.api;


import java.util.Collection;
import java.util.Map;

/**
 * 批量公开用户资料只读端口，不暴露联系方式等隐私字段。
 */
public interface UserPublicProfilePort {

    /** 批量读取公开用户资料（最多 100 个账号），缺失或已注销账号以匿名资料占位。 */
    Map<Long, UserPublicProfileRespDTO> read(Collection<Long> userIds);
}
