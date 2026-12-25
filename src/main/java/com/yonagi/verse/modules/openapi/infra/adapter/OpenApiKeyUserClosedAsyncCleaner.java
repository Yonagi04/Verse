package com.yonagi.verse.modules.openapi.infra.adapter;

import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import com.yonagi.verse.modules.openapi.service.OpenApiKeyService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 账号注销异步清理的 OpenAPI 密钥级联吊销清理器。
 */
@Component
@RequiredArgsConstructor
public class OpenApiKeyUserClosedAsyncCleaner implements UserClosedAsyncCleaner {

    private static final int CLEANER_ORDER = 15;

    private final OpenApiKeyService openApiKeyService;

    @Override
    public int order() {
        return CLEANER_ORDER;
    }

    @Override
    public void cleanClosedUser(Long userId) {
        openApiKeyService.revokeClosedUserKeys(userId);
    }
}
