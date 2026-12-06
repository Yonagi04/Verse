package com.yonagi.verse.modules.skillhub.service;

import com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant;
import com.yonagi.verse.modules.identity.api.UserAccountCleanupGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * SkillHub 域对账号注销同步冻结与异步清理完成门控的实现。
 */
@Component
@RequiredArgsConstructor
public class SkillAccountClosureParticipant implements AccountClosureSyncParticipant, UserAccountCleanupGate {

    private final SkillAccountCleanupService cleanupService;

    @Override
    public int order() {
        return 20;
    }

    @Override
    public void onAccountClosedInTx(Long userId, Object lockToken) {
        cleanupService.freeze(userId);
    }

    @Override
    public boolean isComplete(Long userId) {
        return cleanupService.isComplete(userId);
    }

    @Override
    public boolean isWaitingForRetentionPolicy(Long userId) {
        return cleanupService.isWaitingForRetentionPolicy(userId);
    }
}
