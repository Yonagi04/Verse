package com.yonagi.verse.common.security;

/**
 * 服务器内部已认证会话身份快照；不含原始凭证，禁止用于新会话签发。
 */
public record AuthenticatedSession(
        /** 账号 ID。 */ Long userId,
        /** 用户名。 */ String username,
        /** 会话 ID。 */ String sessionId,
        /** 令牌摘要。 */ String tokenHash,
        /** 过期时间戳（毫秒）。 */ long expiresAtMillis) {
}
