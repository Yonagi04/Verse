package com.yonagi.verse.common.security;

/**
 * 登录会话认证端口，隔离安全过滤器与账号域具体实现。
 */
public interface SessionAuthPort {

    /**
     * 校验登录令牌并返回已认证会话。
     *
     * @param token Bearer 令牌
     * @return 已认证会话快照
     */
    AuthenticatedSession authenticateSession(String token);

    /**
     * 复核既有已认证会话是否仍有效（未过期、未撤销、账号仍活跃）。
     *
     * @param session 首次认证后服务端保存的会话快照
     */
    void requireActive(AuthenticatedSession session);
}
