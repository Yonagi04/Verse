package com.yonagi.verse.modules.tenant.infra.adapter;

import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.UserTenantService;
import com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 账号注销同步阶段中的租户域参与方，严格遵守“租户锁先于用户锁、用户锁后仅复核不加锁、注销后同事务停用锁定租户”的四阶段协议。
 */
@Component
@RequiredArgsConstructor
public class TenantAccountClosureSyncParticipant implements AccountClosureSyncParticipant {

    private final TenantCrudService tenantCrudService;
    private final UserTenantService userTenantService;

    @Override
    public int order() {
        return 10;
    }

    @Override
    public List<String> listBlockingTeamNames(Long userId) {
        return userTenantService.listUntransferredTeamTenantNames(userId);
    }

    @Override
    public Object lockBeforeUserLock(Long userId) {
        return tenantCrudService.lockOwnedTenantsForAccountClosure(userId);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void validateAfterUserLock(Long userId, Object lockToken) {
        tenantCrudService.validateAccountClosureTenantLocks(userId, (List<Long>) lockToken);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onAccountClosedInTx(Long userId, Object lockToken) {
        tenantCrudService.deleteClosedUsersLockedTenants(userId, (List<Long>) lockToken);
    }
}
