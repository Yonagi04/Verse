package com.yonagi.verse.modules.tenant.infra.adapter;

import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.identity.api.PersonalTenantProvisioner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 租户域对新用户个人租户初始化端口的适配实现。
 */
@Component
@RequiredArgsConstructor
public class TenantPersonalProvisionerAdapter implements PersonalTenantProvisioner {

    private final TenantCrudService tenantCrudService;

    @Override
    public Long createPersonalTenant(Long userId, String tenantName) {
        return tenantCrudService.createPersonalTenant(userId, tenantName);
    }
}
