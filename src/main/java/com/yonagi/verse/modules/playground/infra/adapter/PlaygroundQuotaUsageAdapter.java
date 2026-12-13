package com.yonagi.verse.modules.playground.infra.adapter;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.playground.infra.entity.PlaygroundWorkspaceDO;
import com.yonagi.verse.modules.playground.infra.mapper.PlaygroundWorkspaceMapper;
import com.yonagi.verse.modules.tenant.api.TenantQuotaResource;
import com.yonagi.verse.modules.tenant.api.TenantQuotaUsageContributor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 向租户方案域汇报当前成员在目标租户下的 PlayGround 预设数量（命中 idx_owner 索引）。
 */
@Component
@RequiredArgsConstructor
public class PlaygroundQuotaUsageAdapter implements TenantQuotaUsageContributor {

    private final PlaygroundWorkspaceMapper workspaceMapper;

    @Override
    public TenantQuotaResource resource() {
        return TenantQuotaResource.PLAYGROUND_PRESET;
    }

    @Override
    public long countUsage(Long tenantId, Long userId) {
        if (tenantId == null || userId == null) {
            return 0L;
        }
        return workspaceMapper.selectCount(Wrappers.lambdaQuery(PlaygroundWorkspaceDO.class)
                .eq(PlaygroundWorkspaceDO::getTenantId, tenantId)
                .eq(PlaygroundWorkspaceDO::getOwnerUserId, userId)
                .eq(PlaygroundWorkspaceDO::getKind, "PRESET")
                .eq(PlaygroundWorkspaceDO::getDelFlag, 0));
    }
}
