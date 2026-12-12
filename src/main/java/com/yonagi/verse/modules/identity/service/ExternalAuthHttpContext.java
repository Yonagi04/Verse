package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.web.ClientRequestContext;

import java.util.List;
import java.util.Map;

/**
 * 外部认证用例所需的 HTTP 请求快照，避免 {@code jakarta.servlet} 泄漏到服务层。
 */
public record ExternalAuthHttpContext(
        /** 客户端真实 IP 地址。 */ String clientIp,
        /** 客户端 User-Agent 请求头。 */ String userAgent,
        /** Origin 请求头。 */ String origin,
        /** Content-Type 请求头。 */ String contentType,
        /** X-Requested-With 请求头。 */ String requestedWith,
        /** X-External-Flow-Token 请求头。 */ String flowToken,
        /** Authorization 请求头。 */ String authorization,
        /** 授权回调相关的查询参数快照。 */ Map<String, String> parameters,
        /** 浏览器携带的 Cookie 快照列表。 */ List<CookieEntry> cookies) {

    public ExternalAuthHttpContext {
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
        cookies = cookies == null ? List.of() : List.copyOf(cookies);
    }

    /** 单个 Cookie 名称与取值。 */
    public record CookieEntry(
            /** Cookie 名称。 */ String name,
            /** Cookie 取值。 */ String value) {
    }

    public String parameter(String name) {
        return parameters.get(name);
    }

    public ClientRequestContext clientContext() {
        return new ClientRequestContext(clientIp, userAgent);
    }
}
