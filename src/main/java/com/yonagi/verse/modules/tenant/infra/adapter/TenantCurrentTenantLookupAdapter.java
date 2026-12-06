package com.yonagi.verse.modules.tenant.infra.adapter;

import com.yonagi.verse.modules.identity.api.CurrentTenantState;
import com.yonagi.verse.modules.tenant.service.CurrentTenantStateService;
import com.yonagi.verse.modules.identity.api.CurrentTenantLookupPort;
import com.yonagi.verse.modules.identity.api.CurrentTenantSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 租户域对身份域 {@link CurrentTenantLookupPort} 的适配实现。
 */
@Component
@RequiredArgsConstructor
public class TenantCurrentTenantLookupAdapter implements CurrentTenantLookupPort {

    private final CurrentTenantStateService currentTenantStateService;

    @Override
    public CurrentTenantSnapshot resolveCurrentTenant(Long userId) {
        CurrentTenantState state = currentTenantStateService.resolveCurrentTenant(userId);
        if (state == null || !state.isValid()) {
            return CurrentTenantSnapshot.empty();
        }
        return new CurrentTenantSnapshot(state.getTenantId(), state.getName(), state.getType(), state.getRole());
    }
}
