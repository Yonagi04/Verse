package com.yonagi.verse.modules.apikey.infra.adapter;

import com.yonagi.verse.modules.apikey.service.ApiKeyService;
import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 账号注销异步清理的 API Key 撤销清理器。
 */
@Component
@RequiredArgsConstructor
public class ApiKeyUserClosedAsyncCleaner implements UserClosedAsyncCleaner {

    private final ApiKeyService apiKeyService;

    @Override
    public int order() {
        return 10;
    }

    @Override
    public void cleanClosedUser(Long userId) {
        apiKeyService.revokeClosedUsersKeys(userId);
    }
}
