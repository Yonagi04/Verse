package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.QueryAccessPolicy;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 模型调用审计查询访问策略：在命中 {@code @QueryCached} 前实时校验成员资格与当前方案审计权限，
 * 并在无状态 OpenAPI 请求中实时解析目标租户角色并纳入缓存键隔离。
 *
 * <p>降级至免费版或角色降权后立即拦截或隔离历史审计列表与详情查询，避免 24 小时缓存泄漏。</p>
 */
@Component
@RequiredArgsConstructor
public class LlmAuditAccessPolicy implements QueryAccessPolicy {

    private final TenantAccessPort tenantAccess;

    /** 审计访问结果快照（目标租户快照 + 目标租户实时有效角色）。 */
    public record AuditAccess(
            /** 目标租户快照。 */ TenantSnapshot tenant,
            /** 调用方在目标租户中的实时角色。 */ RoleEnum role) {
    }

    /** 实时校验上下文成员资格及当前套餐是否开放调用审计查看。 */
    public TenantSnapshot requireAuditReadable(UserContext ctx, Long tenantId) {
        TenantSnapshot tenant = tenantAccess.requireContext(ctx, tenantId);
        if (!tenant.entitlement().auditEnabled()) {
            throw new ClientException("当前方案不支持查看模型调用审计，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        return tenant;
    }

    /**
     * 实时校验上下文成员资格、方案审计权限，并解析目标租户有效角色。
     * 控制台请求（{@code ctx.getRole() != null}）已在 {@link #requireAuditReadable} 中完成角色一致性核验；
     * 无状态 OpenAPI 请求（{@code ctx.getRole() == null}）从成员关系实时解析角色。
     */
    public AuditAccess requireAuditAccess(UserContext ctx, Long tenantId) {
        TenantSnapshot tenant = requireAuditReadable(ctx, tenantId);
        String roleName = ctx.getRole();
        if (roleName == null) {
            TenantAccessPort.TenantMembershipSnapshot membership =
                    tenantAccess.requireMembership(ctx.getUserId(), tenantId);
            roleName = membership == null ? null : membership.role();
        }
        try {
            return new AuditAccess(tenant, RoleEnum.valueOf(roleName));
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH);
        }
    }

    @Override
    public void check(Object[] args) {
        requireAuditReadable((UserContext) args[0], (Long) args[1]);
    }

    /**
     * 无状态 OpenAPI 请求（{@code UserContext.role == null}）在缓存键中补充目标租户实时角色，
     * 防止同一用户在 ADMIN 与 MEMBER 之间切换时跨角色命中缓存。
     * 仅对成员缺失等 {@link ClientException} 贡献 {@code "NONE"} 以保留 {@link #check(Object[])} 错误顺序，
     * 绝不吞掉数据库等基础设施异常。
     */
    @Override
    public void contributeParameters(List<Object> parameters, Object[] args) {
        if (args == null || args.length < 2
                || !(args[0] instanceof UserContext ctx)
                || ctx.getRole() != null
                || ctx.getUserId() == null
                || !(args[1] instanceof Long tenantId)) {
            return;
        }
        String resolvedRole = "NONE";
        try {
            TenantAccessPort.TenantMembershipSnapshot membership =
                    tenantAccess.requireMembership(ctx.getUserId(), tenantId);
            if (membership != null && membership.role() != null && !membership.role().isBlank()) {
                resolvedRole = membership.role();
            }
        } catch (ClientException ignored) {
            // 非成员等业务拒绝交由随后的 check() 按既定顺序与错误码抛出
        }
        parameters.add(Map.of("resolvedRole", resolvedRole));
    }
}
