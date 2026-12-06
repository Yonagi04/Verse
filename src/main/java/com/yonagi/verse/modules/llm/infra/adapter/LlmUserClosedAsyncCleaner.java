package com.yonagi.verse.modules.llm.infra.adapter;

import com.yonagi.verse.modules.llm.service.LlmManageService;
import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 账号注销异步清理的 LLM 服务清理器。
 */
@Component
@RequiredArgsConstructor
public class LlmUserClosedAsyncCleaner implements UserClosedAsyncCleaner {

    private final LlmManageService llmManageService;

    @Override
    public int order() {
        return 40;
    }

    @Override
    public void cleanClosedUser(Long userId) {
        llmManageService.deleteClosedUsersServices(userId);
    }
}
