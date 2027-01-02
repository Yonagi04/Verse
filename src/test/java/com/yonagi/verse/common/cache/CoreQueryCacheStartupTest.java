package com.yonagi.verse.common.cache;

import com.yonagi.verse.common.resilience.CircuitBreaker;
import com.yonagi.verse.modules.llm.api.ModelResolver;
import com.yonagi.verse.modules.llm.domain.FallbackExecutor;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.mapper.LlmPricingPeakPeriodMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRouteGroupModelMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmRoutePolicyMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServicePricingMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.infra.routing.ModelCatalogRegistry;
import com.yonagi.verse.modules.llm.infra.routing.ModelRuntimeMetricsTracker;
import com.yonagi.verse.modules.llm.infra.routing.SessionStickinessStore;
import com.yonagi.verse.modules.llm.domain.routing.DynamicStickinessPolicy;
import com.yonagi.verse.modules.llm.domain.routing.HardConstraintFilter;
import com.yonagi.verse.modules.llm.domain.routing.HeuristicComplexityClassifier;
import com.yonagi.verse.modules.llm.domain.routing.ModelCapabilityProfileResolver;
import com.yonagi.verse.modules.llm.domain.routing.MultiObjectiveRouteScorer;
import com.yonagi.verse.modules.llm.domain.routing.RequestFeatureExtractor;
import com.yonagi.verse.modules.llm.service.LlmMetadataService;
import com.yonagi.verse.modules.llm.service.OpenAiModelListCacheReader;
import com.yonagi.verse.modules.llm.service.TenantPricingRulesCacheReader;
import com.yonagi.verse.modules.llm.service.routing.LlmRoutingShadowCoordinator;
import com.yonagi.verse.modules.llm.service.routing.ResponsesBindingRouter;
import com.yonagi.verse.modules.llm.service.routing.RouteCandidateCacheReader;
import com.yonagi.verse.modules.llm.service.routing.RouteCandidatePoolEvaluator;
import com.yonagi.verse.modules.llm.service.routing.RouteCandidateSnapshotLoader;
import com.yonagi.verse.modules.llm.service.routing.RoutePolicyResolver;
import com.yonagi.verse.modules.llm.service.routing.RoutingMetricsRecorder;
import com.yonagi.verse.modules.llm.service.routing.SessionStickinessCoordinator;
import com.yonagi.verse.modules.llm.service.routing.SmartModelRouter;
import com.yonagi.verse.modules.llm.infra.config.LlmHttpClientConfig;
import com.yonagi.verse.modules.llm.infra.provider.AdapterRegistry;
import com.yonagi.verse.modules.llm.infra.provider.AnthropicChatAdapter;
import com.yonagi.verse.modules.llm.infra.provider.NativeChatAdapterConfiguration;
import com.yonagi.verse.modules.llm.infra.provider.NativeEmbeddingAdapters;
import com.yonagi.verse.modules.llm.infra.provider.RoutingProviderAdapter;
import com.yonagi.verse.modules.llm.service.ModelAvailabilityChecker;
import com.yonagi.verse.modules.llm.service.ModelRouteCacheReader;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import org.junit.jupiter.api.Tag;

import com.yonagi.verse.support.MySqlTestDatabase;
import com.yonagi.verse.modules.llm.service.DefaultModelResolver;
import com.yonagi.verse.modules.llm.service.DefaultLlmForwardService;
import com.yonagi.verse.modules.llm.service.LlmBlockingExecutionPipeline;
import com.yonagi.verse.modules.llm.service.LlmForwardGuard;
import com.yonagi.verse.modules.llm.service.LlmJsonForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmMediaForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmStreamForwardOrchestrator;
import com.yonagi.verse.modules.llm.service.LlmUsageAuditPublisher;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.budget.service.CostBudgetService;
import com.yonagi.verse.modules.llm.service.PricingResolver;
import com.yonagi.verse.modules.llm.api.CostCalculator;
import com.yonagi.verse.modules.usage.api.UsageNormalizerRegistry;
import com.yonagi.verse.modules.llm.infra.resilience.Resilience4jTimeLimiter;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.modules.usage.api.TokenUsageEventPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 使用真实适配器注册与强制 CGLIB 的容器启动，防止缓存代理破坏依赖装配。 */
@Tag("integration")
class CoreQueryCacheStartupTest {
    private final ApplicationContextRunner dependencies = new ApplicationContextRunner()
            .withUserConfiguration(StartupConfiguration.class)
            .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
            .withBean(AesUtil.class, () -> mock(AesUtil.class))
            .withBean(DomainEventPublisher.class, () -> mock(DomainEventPublisher.class))
            .withBean(TokenUsageEventPublisher.class, () -> mock(TokenUsageEventPublisher.class))
            .withBean(com.yonagi.verse.modules.budget.service.LlmCostBudgetLedger.class, () -> mock(com.yonagi.verse.modules.budget.service.LlmCostBudgetLedger.class))
            .withBean(io.micrometer.core.instrument.MeterRegistry.class, () -> new io.micrometer.core.instrument.simple.SimpleMeterRegistry())
            .withBean(CostBudgetService.class, () -> mock(CostBudgetService.class))
            .withBean(com.yonagi.verse.modules.usage.api.UserModelUsageFactPublisher.class, () -> mock(com.yonagi.verse.modules.usage.api.UserModelUsageFactPublisher.class))
            .withBean(RateLimiter.class, () -> mock(RateLimiter.class))
            .withBean(CircuitBreaker.class, () -> mock(CircuitBreaker.class))
            .withBean(TenantAccessPort.class, () -> mock(TenantAccessPort.class))
            .withBean(FallbackExecutor.class, () -> mock(FallbackExecutor.class))
            .withBean(LlmMetadataService.class, () -> mock(LlmMetadataService.class));

    private final ApplicationContextRunner context = dependencies
            .withBean(QueryCache.class, () -> mock(QueryCache.class))
            .withBean(LlmServiceMapper.class, () -> mock(LlmServiceMapper.class))
            .withBean(LlmServiceCapabilityMapper.class, () -> mock(LlmServiceCapabilityMapper.class))
            .withBean(TenantMapper.class, () -> mock(TenantMapper.class))
            .withBean(LlmServicePricingMapper.class, () -> mock(LlmServicePricingMapper.class))
            .withBean(LlmPricingPeakPeriodMapper.class, () -> mock(LlmPricingPeakPeriodMapper.class))
            .withBean(LlmRoutePolicyMapper.class, () -> mock(LlmRoutePolicyMapper.class))
            .withBean(LlmRouteGroupModelMapper.class, () -> mock(LlmRouteGroupModelMapper.class))
            .withBean(LlmServiceRouteProfileMapper.class, () -> mock(LlmServiceRouteProfileMapper.class));

    @Test void modelResolverAndFinalNativeAdaptersCanStartWithCacheEnabled() {
        context.run(application -> {
            assertThat(application).hasNotFailed();
            assertThat(application).hasSingleBean(ModelResolver.class);
            assertThat(application).hasSingleBean(LlmForwardService.class);
            assertThat(org.springframework.aop.support.AopUtils.isAopProxy(application.getBean(ModelRouteCacheReader.class))).isTrue();
            assertThat(org.springframework.aop.support.AopUtils.isAopProxy(application.getBean("anthropicChatAdapter"))).isFalse();
            assertThat(application.getBean("anthropicChatAdapter")).isInstanceOf(AnthropicChatAdapter.class);
            assertThat(application.getBean("ollamaEmbeddingAdapter")).isInstanceOf(NativeEmbeddingAdapters.Ollama.class);
        });
    }

    @Test void realCacheAndMybatisInfrastructureHaveNoStartupDependencyCycle() {
        dependencies.withUserConfiguration(PersistenceConfiguration.class)
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration.class))
                .withBean(org.redisson.api.RedissonClient.class, () -> mock(org.redisson.api.RedissonClient.class))
                .run(application -> {
                    assertThat(application).hasNotFailed();
                    assertThat(application).hasSingleBean(LlmForwardService.class);
                    assertThat(application).hasSingleBean(QueryCache.class);
                    assertThat(application).hasSingleBean(CoreQueryCacheAspect.class);
                    assertThat(application.getBean(org.apache.ibatis.session.SqlSessionFactory.class)
                            .getConfiguration().getInterceptors()).anyMatch(QueryWriteInterceptor.class::isInstance);
                });
    }

    @Configuration(proxyBeanMethods = false)
    @org.mybatis.spring.annotation.MapperScan(
            basePackages = "com.yonagi.verse",
            annotationClass = org.apache.ibatis.annotations.Mapper.class)
    @Import({QueryCache.class, QueryCacheProperties.class, QueryWriteInterceptor.class, QueryFenceRecovery.class})
    static class PersistenceConfiguration {
        @Bean(destroyMethod = "close")
        MySqlTestDatabase database() {
            return MySqlTestDatabase.create();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @Import({QueryCatalogue.class, CoreQueryCacheAspect.class, NoQueryAccess.class, HourlyCacheBehavior.class,
            ModelAvailabilityChecker.class, ModelRouteCacheReader.class, DefaultModelResolver.class,
            AdapterRegistry.class,
            LlmHttpClientConfig.class, NativeChatAdapterConfiguration.class, NativeEmbeddingAdapters.Registrations.class,
            RoutingProviderAdapter.class, LlmForwardGuard.class, LlmUsageAuditPublisher.class,
            LlmBlockingExecutionPipeline.class, LlmJsonForwardOrchestrator.class,
            LlmStreamForwardOrchestrator.class, LlmMediaForwardOrchestrator.class,
            DefaultLlmForwardService.class, OpenAiModelListCacheReader.class,
            TenantPricingRulesCacheReader.class, PricingResolver.class,
            LlmRoutingProperties.class, ModelCatalogRegistry.class, ModelCapabilityProfileResolver.class,
            RequestFeatureExtractor.class, HeuristicComplexityClassifier.class, HardConstraintFilter.class,
            MultiObjectiveRouteScorer.class, ModelRuntimeMetricsTracker.class,
            RouteCandidateCacheReader.class, RoutingMetricsRecorder.class, RoutePolicyResolver.class,
            RouteCandidateSnapshotLoader.class, DynamicStickinessPolicy.class, SessionStickinessStore.class,
            SessionStickinessCoordinator.class, ResponsesBindingRouter.class, RouteCandidatePoolEvaluator.class,
            SmartModelRouter.class, LlmRoutingShadowCoordinator.class,
            CostCalculator.class, UsageNormalizerRegistry.class, Resilience4jTimeLimiter.class})
    static class StartupConfiguration { }
}
