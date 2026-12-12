package com.yonagi.verse.modules.tenant.infra.adapter;

import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.UserTenantService;
import com.yonagi.verse.modules.identity.api.UserClosedAsyncCleaner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 账号注销异步清理的租户与成员关系清理器。
 */
@Component
@RequiredArgsConstructor
public class TenantUserClosedAsyncCleaner implements UserClosedAsyncCleaner {

    private final UserTenantService userTenantService;
    private final TenantCrudService tenantCrudService;

    @Override
    public int order() {
        return 20;
    }

    @Override
    public void cleanClosedUser(Long userId) {
        userTenantService.leaveClosedUsersTenants(userId);
        tenantCrudService.deleteClosedUsersPersonalAndSoleMemberTenants(userId);
    }
}
