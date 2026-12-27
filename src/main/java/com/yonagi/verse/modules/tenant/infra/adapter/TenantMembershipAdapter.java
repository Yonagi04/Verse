package com.yonagi.verse.modules.tenant.infra.adapter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.infra.projection.AdministratorContactsProjection;
import com.yonagi.verse.modules.tenant.service.TenantAccessPolicy;
import com.yonagi.verse.modules.tenant.service.UserTenantService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 租户成员关系与元数据只读适配器，隔离下游模块对租户实体及 Mapper 的直接依赖。
 */
@Component
@RequiredArgsConstructor
public class TenantMembershipAdapter implements TenantMembershipPort {

    private final UserTenantService userTenantService;
    private final TenantMapper tenantMapper;
    private final UserTenantMapper userTenantMapper;

    @Override
    public boolean isUserJoinedTenant(Long userId, Long tenantId) {
        return Boolean.TRUE.equals(userTenantService.isUserJoinedTenant(userId, tenantId));
    }

    @Override
    public String getRoleByUserIdAndTenantId(Long userId, Long tenantId) {
        return userTenantService.getRoleByUserIdAndTenantId(userId, tenantId);
    }

    @Override
    public List<Long> listActiveMemberUserIds(Long tenantId) {
        return userTenantService.getTenantAllMembers(tenantId).stream()
                .map(UserTenantDO::getUserId)
                .toList();
    }

    @Override
    public List<Long> listActiveAdminUserIds(Long tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        List<Long> ids = tenantMapper.selectActiveAdminUserIds(tenantId);
        return ids == null ? List.of() : ids;
    }

    @Override
    public List<Long> listActiveTenantIdsByUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        List<UserTenantDO> rows = userTenantMapper.selectOverviewMemberships(userId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream().map(UserTenantDO::getTenantId).distinct().toList();
    }

    @Override
    public Optional<TenantAccessPort.TenantMembershipSnapshot> findActiveMembership(Long userId, Long tenantId) {
        UserTenantDO membership = userTenantMapper.selectActiveMembership(userId, tenantId);
        return Optional.ofNullable(membership).map(TenantAccessPolicy::toMembershipSnapshot);
    }

    @Override
    public Optional<TenantAccessPort.TenantSnapshot> findTenant(Long tenantId, boolean activeOnly) {
        if (tenantId == null) {
            return Optional.empty();
        }
        LambdaQueryWrapper<TenantDO> query = Wrappers.lambdaQuery(TenantDO.class)
                .eq(TenantDO::getTenantId, tenantId)
                .eq(TenantDO::getDelFlag, 0);
        if (activeOnly) {
            query.eq(TenantDO::getStatus, 1);
        }
        return Optional.ofNullable(tenantMapper.selectOne(query)).map(TenantAccessPolicy::toSnapshot);
    }

    @Override
    public AdministratorContactsSummary administratorContacts(Long tenantId) {
        AdministratorContactsProjection stats = tenantMapper.administratorContacts(tenantId);
        if (stats == null) {
            return new AdministratorContactsSummary(0, 0, 0);
        }
        return new AdministratorContactsSummary(stats.total(), stats.missingPhoneCount(), stats.missingEmailCount());
    }

    @Override
    public String recipientRole(Long tenantId, Long userId) {
        return tenantMapper.recipientRole(tenantId, userId);
    }
}
