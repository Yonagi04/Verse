package com.yonagi.verse.common.web;

/**
 * 与 Servlet API 解耦的客户端请求元数据快照，供认证与登录会话用例读取。
 */
public record ClientRequestContext(
        /** 客户端真实 IP 地址。 */ String clientIp,
        /** 客户端 User-Agent 请求头。 */ String userAgent) {

    public static ClientRequestContext empty() {
        return new ClientRequestContext(null, null);
    }
}
