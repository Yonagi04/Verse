package com.yonagi.verse.common.web;

import com.yonagi.verse.common.util.DeviceUtil;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Web 边界辅助：将 {@link HttpServletRequest} 提取为无 Servlet 依赖的 {@link ClientRequestContext}。
 */
public final class ClientRequestContexts {

    private ClientRequestContexts() {
    }

    public static ClientRequestContext from(HttpServletRequest request) {
        if (request == null) {
            return ClientRequestContext.empty();
        }
        return new ClientRequestContext(DeviceUtil.getClientIp(request), request.getHeader("User-Agent"));
    }
}
