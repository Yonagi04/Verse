package com.yonagi.verse.common.security;

import org.springframework.messaging.simp.stomp.StompCommand;

/**
 * WebSocket STOMP 会话认证与授权端口，隔离安全通道拦截器与通知/会话实现。
 */
public interface WebSocketSessionPort {

    /** 绑定连接身份并返回认证后的用户 ID。 */
    Long connectUser(String connectionId, String token);

    /** 校验入站 STOMP 命令及订阅目的地权限。 */
    void authorizeInbound(String connectionId, StompCommand command, String destination);

    /** 出站投递前复核连接与登录会话仍然有效。 */
    void requireActive(String connectionId);

    /** 传输层真实断连后的幂等清理。 */
    void disconnected(String connectionId);
}
