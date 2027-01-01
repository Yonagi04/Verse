package com.yonagi.verse.common.cache;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 所有 GET 必须显式分类，新增核心接口不能静默遗漏缓存策略。 */
class QueryCatalogueCoverageTest {
    private static final Map<String, String> CORE = new LinkedHashMap<>();
    static {
        add("/api/v1/users/me", "UserServiceImpl.getCurrentUser");
        add("/api/v1/skills/me/favorite-folders", "SkillFavoriteQueryService.folders");
        add("/api/v1/skills/me/favorites", "SkillFavoriteQueryService.page");
        add("/api/v1/skills/me/favorites/statuses", "SkillFavoriteQueryService.statuses");
        add("/api/v1/users/getUserInfo", "UserServiceImpl.getUserInfo");
        add("/api/v1/users/me/login-history", "LoginHistoryServiceImpl.getLoginHistoryList");
        add("/api/v1/tenants", "TenantCrudServiceImpl.listTenants");
        add("/api/v1/tenants/{tenantId}/info", "TenantCrudServiceImpl.getTenantInfo");
        add("/api/v1/tenants/{tenantId}/settings", "TenantSettingsServiceImpl.getSettings");
        add(
                "/api/v1/tenants/{tenantId}/activities/status",
                "TenantActivityQueryServiceImpl.getStatus");
        add(
                "/api/v1/tenants/{tenantId}/activities",
                "TenantActivityQueryServiceImpl.listActivities");
        add("/api/v1/api-keys/{tenantId}/list", "ApiKeyServiceImpl.listApiKeys");
        add(
                "/api/v1/tenants/invites/{inviteCode}/info",
                "TenantInviteServiceImpl.getTenantAndInviteCodeInfo");
        add("/api/v1/tenants/{tenantId}/members", "TenantMembershipServiceImpl.listTenantMembers");
        add(
                "/api/v1/tenants/{tenantId}/join-requests",
                "TenantApprovalServiceImpl.listJoinRequests");
        add(
                "/api/v1/tenants/{tenantId}/join-requests/unreviewed-count",
                "TenantApprovalServiceImpl.getUnreviewedJoinReqCount");
        add("/api/v1/tenants/overview", "TenantOverviewServiceImpl.batch");
        add("/api/v1/tenants/{tenantId}/overview", "TenantOverviewServiceImpl.detail");
        add("/api/v1/llm-service/{tenantId}/list", "LlmManageServiceImpl.listLlmService");
        add("/api/v1/llm-service/tags", "LlmManageServiceImpl.listTags");
        add("/api/v1/llm-service/{tenantId}/info/{serviceId}", "LlmManageServiceImpl.getLlmInfo");
        add(
                "/api/v1/llm-service/{tenantId}/get-llm-count",
                "LlmManageServiceImpl.getLlmServiceCount");
        add("/api/v1/notifications", "NotificationServiceImpl.getNotificationList");
        add(
                "/api/v1/notifications/unread-count",
                "NotificationServiceImpl.getUnreadNotificationCount");
        add("/api/v1/notifications/recent", "NotificationServiceImpl.getRecentNotifications");
        add("/api/v1/tenants/{tenantId}/playground/models", "PlaygroundServiceImpl.models");
        add(
                "/api/v1/tenants/{tenantId}/playground/workbench/models",
                "PlaygroundWorkbenchServiceImpl.models");
        add(
                "/api/v1/tenants/{tenantId}/playground/workbench/{kind:groups|presets}",
                "PlaygroundWorkbenchServiceImpl.list");
        add(
                "/api/v1/tenants/{tenantId}/playground/workbench/{kind:groups|presets}/{id}",
                "PlaygroundWorkbenchServiceImpl.detail");
        add("/api/v1/openai/models", "LlmForwardServiceImpl.listModels");
        add("/api/v1/audit/{tenantId}/list", "LlmAuditServiceImpl.listAudit");
        add("/api/v1/audit/{tenantId}/detail/{auditId}", "LlmAuditServiceImpl.getAuditDetail");
        add("/api/v1/usage/{tenantId}/dashboard", "UsageReportServiceImpl.dashboard");
        add("/api/v1/usage/{tenantId}/overview", "UsageReportServiceImpl.query");
        add("/api/v1/usage/{tenantId}/timeseries", "UsageReportServiceImpl.query");
        add("/api/v1/usage/{tenantId}/breakdown", "UsageReportServiceImpl.breakdown");
        add("/api/v1/usage/{tenantId}/filters", "UsageReportServiceImpl.filterOptions");
        // OpenAPI 开放平台首批次租户域读接口（复用对应 @QueryCached 策略）
        add("/openapi/v1/tenants", "TenantCrudService.listTenantsForOpenApi");
        add("/openapi/v1/tenants/{tenantId}", "TenantCrudServiceImpl.getTenantInfo");
        add("/openapi/v1/tenants/{tenantId}/overview", "TenantOverviewServiceImpl.detail");
        add("/openapi/v1/tenants/{tenantId}/members", "TenantMembershipServiceImpl.listTenantMembers");
        add("/openapi/v1/tenants/{tenantId}/join-requests", "TenantApprovalServiceImpl.listJoinRequests");
        add("/openapi/v1/tenants/{tenantId}/settings", "TenantSettingsServiceImpl.getSettings");
        add("/openapi/v1/tenants/{tenantId}/activities", "TenantActivityQueryServiceImpl.listActivities");
        // OpenAPI 开放平台第二批次网关核心三域读接口（复用对应 @QueryCached 策略）
        add("/openapi/v1/tenants/{tenantId}/api-keys", "ApiKeyServiceImpl.listApiKeys");
        add("/openapi/v1/tenants/{tenantId}/usage/dashboard", "UsageReportServiceImpl.dashboard");
        add("/openapi/v1/tenants/{tenantId}/usage/overview", "UsageReportServiceImpl.query");
        add("/openapi/v1/tenants/{tenantId}/usage/timeseries", "UsageReportServiceImpl.query");
        add("/openapi/v1/tenants/{tenantId}/usage/breakdown", "UsageReportServiceImpl.breakdown");
        add("/openapi/v1/tenants/{tenantId}/usage/filters", "UsageReportServiceImpl.filterOptions");
        add("/openapi/v1/llm/tags", "LlmManageServiceImpl.listTags");
        add("/openapi/v1/tenants/{tenantId}/llm-services", "LlmManageServiceImpl.listLlmService");
        add("/openapi/v1/tenants/{tenantId}/llm-services/{serviceId}", "LlmManageServiceImpl.getLlmInfo");
        add("/openapi/v1/tenants/{tenantId}/llm-audits", "LlmAuditServiceImpl.listAudit");
        add("/openapi/v1/tenants/{tenantId}/llm-audits/{auditId}", "LlmAuditServiceImpl.getAuditDetail");
        // OpenAPI 开放平台第三阶段站内通知读接口（复用对应 @QueryCached 策略）
        add("/openapi/v1/notifications", "NotificationServiceImpl.getNotificationList");
        add("/openapi/v1/notifications/unread-count", "NotificationServiceImpl.getUnreadNotificationCount");
        add("/openapi/v1/tenants/{tenantId}/notifications/recent", "NotificationServiceImpl.getRecentNotifications");
    }
    private static void add(String path, String policy) { CORE.put(path, policy); }

    private static final Set<String> EXCEPTIONS =
            Set.of(
                    "/api/v1/users/hasUsername",
                    "/api/v1/users/logout",
                    "/api/v1/users/account/cancel/prepare",
                    "/api/v1/users/me/devices",
                    "/api/v1/users/me/external-accounts",
                    "/api/v1/auth/external/providers",
                    // 本人高基数短查询和实时联系方式准备度，首版不缓存。
                    "/api/v1/users/me/cost-alert",
                    "/api/v1/users/me/activity-calendar",
                    // Skill公开状态/账号、私人任务及短效能力必须实时；词表低成本，不引入查询缓存。
                    "/api/v1/skills",
                    "/api/v1/skills/options",
                    "/api/v1/skills/lookup",
                    "/api/v1/skills/{skillId:[0-9]+}",
                    "/api/v1/skills/downloads/{token:[a-f0-9]{64}}",
                    // 文件清单和正文复用实时版本授权，内容有界且不跨请求缓存。
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/files",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/files/content",
                    // 私人版本/确认/正文按账号及修订实时授权，有界且低复用，首期不缓存。
                    "/api/v1/skills/{skillId:[0-9]+}/versions",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/changes",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/comparison",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/history-files",
                    "/api/v1/skills/{skillId:[0-9]+}/versions/{versionId:[0-9]+}/history-files/content",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace/changes",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace/comparison",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace/files",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace/files/content",
                    "/api/v1/skills/{skillId:[0-9]+}/workspace/publication-preview",
                    "/api/v1/skills/{skillId:[0-9]+}/publication-results/{publishKey}",
                    // 评论读取实时权限与本人反应状态；有界分页结果不缓存。
                    "/api/v1/skills/{skillId:[0-9]+}/comments",
                    "/api/v1/skills/{skillId:[0-9]+}/comments/{rootId}/replies",
                    "/api/v1/skills/me/publications",
                    "/api/v1/skills/drafts/{draftId:[0-9]+}",
                    "/api/v1/skills/imports/{jobId:[0-9]+}",
                    // 私人快照清单按账号/当前制品实时校验，有界分页不缓存。
                    "/api/v1/skills/drafts/{draftId:[0-9]+}/files",
                    "/api/v1/skills/imports/{jobId:[0-9]+}/candidates",
                    "/api/v1/skills/submissions/{submissionId:[0-9]+}",
                    "/api/v1/auth/external/callback/{provider}",
                    "/api/v1/auth/external/flows/{id}",
                    "/api/v1/tenants/{tenantId}/playground/status",
                    "/api/v1/tenants/{tenantId}/playground/prompts",
                    "/api/v1/tenants/{tenantId}/playground/sessions",
                    "/api/v1/tenants/{tenantId}/playground/sessions/{sessionId}",
                    "/api/v1/notifications/{notificationId}",
                    // 邀请自然过期需要实时筛选；只查当前页，不缓存整个租户候选集合。
                    "/api/v1/tenants/{tenantId}/invites",
                    // 租户套餐、跨模块实时配额及软锁定状态按当前权益实时聚合，不走查询缓存。
                    "/api/v1/tenants/{tenantId}/plan",
                    // 租户智能路由策略、自定义命名路由组与启用模型合并画像为低频控制面读，需实时聚合套餐权益、失效模型诊断与乐观锁版本，显式不缓存。
                    "/api/v1/llm-routing/policy",
                    "/api/v1/llm-routing/groups",
                    // 智能路由效果分析依赖高频写表 t_token_usage / t_llm_audit_log（90d 封顶直查防写栅栏风暴）；影子报表直读 Redis 预聚合日桶，均显式不走查询缓存。
                    "/api/v1/llm-routing/analytics",
                    "/api/v1/llm-routing/shadow-report",
                    // 支付渠道目录仅读内存配置，订单状态、列表与自动续费订阅实时态要求强实时 0 陈旧，显式不缓存。
                    "/api/v1/billing/providers",
                    "/api/v1/billing/orders/list",
                    "/api/v1/billing/orders/{orderNo}/info",
                    "/api/v1/billing/subscriptions/current",
                    // 实时成本快照参与熔断判断，不允许通过查询缓存返回旧状态。
                    "/api/v1/api-keys/{tenantId}/{apiKeyId}/cost-status",
                    "/api/v1/llm-services/{serviceId}/cost-status",
                    "/api/v1/llm-services/cost-status",
                    "/api/v1/tenants/{tenantId}/cost-status",
                    "/api/v1/tenants/{tenantId}/cost-notification-readiness",
                    "/api/v1/cost-reconciliation-batches/{batchCode}/cases",
                    "/api/v1/cost-reconciliation-batches/{batchCode}/cases/{caseId}",
                    "/api/v1/llm-services/cost-notification-readiness",
                    "/api/v1/usage/{tenantId}/export",
                    // 个人中心 OpenAPI 密钥列表低频有界且需实时展示自然过期、最近使用时间与来源 IP，显式不缓存；Scope 目录为纯内存常量。
                    "/api/v1/openapi-keys",
                    "/api/v1/openapi-keys/scopes",
                    // OpenAPI 邀请码列表存在自然过期实时筛选、套餐接口需跨模块实时聚合配额水位，单 Key 成本水位强实时，显式不缓存。
                    "/openapi/v1/tenants/{tenantId}/invites",
                    "/openapi/v1/tenants/{tenantId}/plan",
                    "/openapi/v1/tenants/{tenantId}/api-keys/{apiKeyId}/cost-status",
                    // OpenAPI 第三阶段：密钥自检、个人活动日历、实时成本水位/渠道就绪度、个人预警、单条通知归属校验及财务账单/订阅强实时，显式不缓存。
                    "/openapi/v1/users/me",
                    "/openapi/v1/users/me/activity-calendar",
                    "/openapi/v1/users/me/cost-alert",
                    "/openapi/v1/notifications/{notificationId}",
                    "/openapi/v1/tenants/{tenantId}/cost-status",
                    "/openapi/v1/tenants/{tenantId}/cost-notification-readiness",
                    "/openapi/v1/tenants/{tenantId}/llm-services/{serviceId}/cost-status",
                    "/openapi/v1/tenants/{tenantId}/llm-services/cost-status",
                    "/openapi/v1/tenants/{tenantId}/llm-services/cost-notification-readiness",
                    "/openapi/v1/billing/providers",
                    "/openapi/v1/tenants/{tenantId}/billing/orders",
                    "/openapi/v1/tenants/{tenantId}/billing/orders/{orderNo}",
                    "/openapi/v1/tenants/{tenantId}/billing/subscription");

    @Test void everyCoreGetHasPolicyAndEveryGetIsClassified() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> routes = new TreeSet<>();
        for (var bean : scanner.findCandidateComponents("com.yonagi.verse")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (!QueryCacheTestSupport.isProductionClass(type)) {
                continue;
            }
            RequestMapping base = type.getAnnotation(RequestMapping.class);
            String basePath = base != null && base.value().length > 0 ? base.value()[0] : "";
            for (var method : type.getDeclaredMethods()) {
                GetMapping mapping = method.getAnnotation(GetMapping.class);
                if (mapping == null) continue;
                String[] paths = mapping.value().length == 0 ? new String[]{""} : mapping.value();
                for (String path : paths) routes.add(basePath + path);
            }
        }
        Set<String> classified = new TreeSet<>(CORE.keySet()); classified.addAll(EXCEPTIONS);
        assertEquals(classified, routes, "新增 GET 必须明确缓存策略或业务例外");
        assertEquals(58, CORE.size());
        QueryCatalogue catalogue = QueryCacheTestSupport.catalogue();
        for (String entry : CORE.values()) {
            assertTrue(catalogue.policies().values().stream().anyMatch(policy -> policy.name().equals(entry)), entry);
        }
        var pointcut = new org.springframework.aop.aspectj.AspectJExpressionPointcut();
        pointcut.setExpression(
                CoreQueryCacheAspect.class
                        .getMethod("query", org.aspectj.lang.ProceedingJoinPoint.class)
                        .getAnnotation(org.aspectj.lang.annotation.Around.class)
                        .value());
        for (var entry : catalogue.policies().entrySet()) {
            var method = entry.getKey();
            var policy = entry.getValue();
            // 直接使用发现的方法元数据，新实现类或子包不需要再扩展测试中的类名查找清单。
            assertTrue(pointcut.matches(method, method.getDeclaringClass()), policy.name());
            assertFalse(policy.tables().isEmpty());
        }
    }
}
