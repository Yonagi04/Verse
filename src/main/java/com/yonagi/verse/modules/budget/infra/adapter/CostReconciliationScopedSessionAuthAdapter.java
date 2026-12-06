package com.yonagi.verse.modules.budget.infra.adapter;

import com.yonagi.verse.modules.budget.service.CostReconciliationSessionService;
import com.yonagi.verse.common.security.AuthenticatedSession;
import com.yonagi.verse.common.security.CostReconciliationSessionRoutes;
import com.yonagi.verse.common.security.ScopedSessionAuthPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 将成本补账受限短期凭证机制适配到安全过滤器的通用受限会话端口。 */
@Component
@RequiredArgsConstructor
public class CostReconciliationScopedSessionAuthAdapter implements ScopedSessionAuthPort {

    private final CostReconciliationSessionService sessions;

    @Override
    public boolean supportsCredential(String token) {
        return token != null && CostReconciliationSessionService.isScopedCredential(token);
    }

    @Override
    public boolean requiresNoStore(String path) {
        return CostReconciliationSessionRoutes.HANDOFF_PATH.equals(path)
                || CostReconciliationSessionRoutes.EXCHANGE_PATH.equals(path);
    }

    @Override
    public boolean isAccountScopedPath(String path) {
        return path != null && (path.startsWith(CostReconciliationSessionRoutes.BATCHES_PREFIX)
                || CostReconciliationSessionRoutes.HANDOFF_PATH.equals(path));
    }

    @Override
    public boolean isHandoffPath(String path) {
        return CostReconciliationSessionRoutes.HANDOFF_PATH.equals(path);
    }

    @Override
    public String parentIdentityAttribute() {
        return CostReconciliationSessionRoutes.PARENT_IDENTITY_ATTRIBUTE;
    }

    @Override
    public Object toParentIdentityAttribute(AuthenticatedSession session) {
        return session;
    }

    @Override
    public AuthenticatedSession authenticateScoped(String token, String method, String path) {
        return sessions.authenticate(token, CostReconciliationSessionRoutes.scopedBatch(method, path));
    }
}
