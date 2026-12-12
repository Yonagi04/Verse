package com.yonagi.verse.common.security;

/**
 * 受限范围短期凭证认证端口（例如成本补账专用的批次凭证），隔离安全过滤器与具体业务域。
 */
public interface ScopedSessionAuthPort {

    /** 判断令牌是否为本端口处理的受限范围凭证。 */
    boolean supportsCredential(String token);

    /** 判断路径是否要求设置 Cache-Control: no-store。 */
    boolean requiresNoStore(String path);

    /** 判断路径是否为账号级作用域（无需加载当前租户上下文）。 */
    boolean isAccountScopedPath(String path);

    /** 判断路径是否为交接签发路径（需向请求属性透传父会话身份）。 */
    boolean isHandoffPath(String path);

    /** 交接签发路径对应的父会话请求属性名。 */
    String parentIdentityAttribute();

    /** 将认证会话转换为下游交接控制器期望的属性对象。 */
    Object toParentIdentityAttribute(AuthenticatedSession session);

    /** 按请求方法与路径校验受限凭证并返回原账号会话。 */
    AuthenticatedSession authenticateScoped(String token, String method, String path);
}
