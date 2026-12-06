package com.yonagi.verse.common.cache;

import com.yonagi.verse.modules.apikey.infra.adapter.ApiKeyLastUsedWriteExemption;
import com.yonagi.verse.modules.apikey.service.ApiKeyListCacheBehavior;
import com.yonagi.verse.modules.apikey.service.ApiKeyListStateAssembler;
import com.yonagi.verse.modules.llm.service.LiveModelBindingCacheBehavior;
import com.yonagi.verse.modules.llm.service.LiveModelRouteCacheBehavior;
import com.yonagi.verse.modules.llm.service.ModelAvailabilityChecker;
import com.yonagi.verse.modules.playground.service.WorkbenchListCacheBehavior;
import com.yonagi.verse.modules.playground.service.WorkbenchModelPricingAssembler;
import com.yonagi.verse.modules.playground.service.WorkbenchModelsCacheBehavior;
import com.yonagi.verse.modules.usage.service.UsageReportWindowCacheBehavior;
import com.yonagi.verse.modules.tenant.service.TenantOverviewCacheBehavior;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/** 独立测试使用与启动发现相同的注解元数据，不创建业务服务。 */
final class QueryCacheTestSupport {
    private QueryCacheTestSupport() { }

    static QueryWriteInterceptor interceptor(QueryCache cache) {
        QueryCatalogue catalogue = catalogue();
        return new QueryWriteInterceptor(cache, catalogue, new QueryFenceRecovery(cache, catalogue,
                new QueryCacheProperties(), new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                java.util.List.of(new ApiKeyLastUsedWriteExemption()));
    }

    static QueryCatalogue catalogue() {
        QueryCatalogue catalogue = new QueryCatalogue();
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        for (var bean : scanner.findCandidateComponents("com.yonagi.verse")) {
            try {
                Class<?> type = Class.forName(bean.getBeanClassName());
                if (isProductionClass(type)) {
                    catalogue.register(type);
                }
            } catch (ClassNotFoundException error) {
                throw new AssertionError(error);
            }
        }
        return catalogue;
    }

    static boolean isProductionClass(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        return source == null || source.getLocation() == null
                || !source.getLocation().toString().contains("test-classes");
    }

    static QueryCatalogue.Policy policy(String owner, String method) {
        return catalogue().policies().values().stream()
                .filter(policy -> policy.name().equals(owner + "." + method)).findFirst().orElseThrow();
    }

    static CoreQueryCacheAspect aspect(QueryCache cache, Object... collaborators) {
        var beans = new DefaultListableBeanFactory();
        var availability = findOrMock(ModelAvailabilityChecker.class, collaborators);
        var apiKeyAssembler = findOrMock(ApiKeyListStateAssembler.class, collaborators);
        var workbenchAssembler = findOrMock(WorkbenchModelPricingAssembler.class, collaborators);
        beans.registerSingleton("hourly", new HourlyCacheBehavior());
        beans.registerSingleton("overview", new TenantOverviewCacheBehavior());
        beans.registerSingleton("reportWindow", new UsageReportWindowCacheBehavior());
        beans.registerSingleton("workbenchModels", new WorkbenchModelsCacheBehavior(workbenchAssembler));
        beans.registerSingleton("workbenchList", new WorkbenchListCacheBehavior());
        beans.registerSingleton("apiKeys", new ApiKeyListCacheBehavior(cache, apiKeyAssembler));
        beans.registerSingleton("liveModelRoute", new LiveModelRouteCacheBehavior(availability));
        beans.registerSingleton("liveModelBinding", new LiveModelBindingCacheBehavior(availability));
        for (Class<? extends QueryAccessPolicy> type : catalogue().policies().values().stream().map(QueryCatalogue.Policy::access).distinct().toList()) {
            if (type == NoQueryAccess.class) {
                continue;
            }
            QueryAccessPolicy policy = findOrMock(type, collaborators);
            beans.registerSingleton("access-" + type.getName(), policy);
        }
        return new CoreQueryCacheAspect(cache, beans);
    }

    private static <T> T findOrMock(Class<T> type, Object... collaborators) {
        return Arrays.stream(collaborators)
                .filter(type::isInstance)
                .map(type::cast)
                .findFirst()
                .orElseGet(() -> org.mockito.Mockito.mock(type));
    }
}
