package com.yonagi.verse.modules.tenant.api;

import com.yonagi.verse.common.cache.QueryAccessPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 团队管理员专属查询的缓存前实时权限校验策略。
 *
 * <p>在查询缓存命中、回源和降级路径均强制核验目标团队租户有效、用户为有效成员且具备管理员角色，
 * 防止无状态 OpenAPI 或控制台请求从缓存绕过管理员权限校验。</p>
 */
@Component
@RequiredArgsConstructor
public class TeamAdminQueryAccess implements QueryAccessPolicy {

    private final TenantAccessPort access;

    @Override
    public void check(Object[] args) {
        access.requireTeamAdmin((Long) args[0], (Long) args[1]);
    }
}
