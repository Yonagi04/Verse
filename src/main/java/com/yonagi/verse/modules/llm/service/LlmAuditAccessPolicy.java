package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.QueryAccessPolicy;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 模型调用审计查询访问策略：在命中 {@code @QueryCached} 前实时校验成员资格与当前方案审计权限。
 *
 * <p>降级至免费版后立即拦截所有历史审计列表与详情查询，避免 24 小时缓存泄漏。</p>
 */
@Component
@RequiredArgsConstructor
public class LlmAuditAccessPolicy implements QueryAccessPolicy {

    private final TenantAccessPort tenantAccess;

    /** 实时校验上下文成员资格及当前套餐是否开放调用审计查看。 */
    public TenantSnapshot requireAuditReadable(UserContext ctx, Long tenantId) {
        TenantSnapshot tenant = tenantAccess.requireContext(ctx, tenantId);
        if (!tenant.entitlement().auditEnabled()) {
            throw new ClientException("当前方案不支持查看模型调用审计，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        return tenant;
    }

    @Override
    public void check(Object[] args) {
        requireAuditReadable((UserContext) args[0], (Long) args[1]);
    }
}
