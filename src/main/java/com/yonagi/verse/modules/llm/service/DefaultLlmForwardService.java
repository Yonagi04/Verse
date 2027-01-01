package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ChatMessage;
import com.yonagi.verse.modules.llm.api.ForwardResult;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PlaygroundAutoStreamResult;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.StreamForwardResult;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import com.yonagi.verse.modules.llm.service.routing.SmartModelRouter;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * LLM 转发服务门面：对外保持稳定 {@link LlmForwardService} 契约，按协议族委托至独立编排器。
 */
@Service
@RequiredArgsConstructor
public class DefaultLlmForwardService implements LlmForwardService {

    private final LlmJsonForwardOrchestrator jsonOrchestrator;
    private final LlmStreamForwardOrchestrator streamOrchestrator;
    private final LlmMediaForwardOrchestrator mediaOrchestrator;
    private final LlmServiceMapper llmServiceMapper;
    private OpenAiModelListCacheReader modelListCacheReader;
    private TenantAccessPort tenantAccess;
    private SmartModelRouter smartModelRouter;

    @Autowired(required = false)
    public void setModelListCacheReader(OpenAiModelListCacheReader modelListCacheReader) {
        this.modelListCacheReader = modelListCacheReader;
    }

    @Autowired(required = false)
    public void setTenantAccess(TenantAccessPort tenantAccess) {
        this.tenantAccess = tenantAccess;
    }

    @Autowired(required = false)
    public void setSmartModelRouter(SmartModelRouter smartModelRouter) {
        this.smartModelRouter = smartModelRouter;
    }

    @Override
    public String chatCompletion(UserContext ctx, String body, String requestId, Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletion(ctx, ModelOperation.CHAT_COMPLETIONS, body, requestId, requestStartedAt);
    }

    @Override
    public ForwardResult chatCompletionWithHeaders(UserContext ctx, String body, RouteRequestOptions options,
                                                   String requestId, Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletionWithHeaders(
                ctx, ModelOperation.CHAT_COMPLETIONS, body, options, requestId, requestStartedAt);
    }

    @Override
    public void preflight(UserContext ctx, ModelOperation operation, String body) {
        jsonOrchestrator.preflight(ctx, operation, body);
    }

    @Override
    public void preflight(UserContext ctx, ModelOperation operation, String body, RouteRequestOptions options) {
        jsonOrchestrator.preflight(ctx, operation, body, options);
    }

    @Override
    public String jsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                 String requestId, Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletion(ctx, operation, body, requestId, requestStartedAt);
    }

    @Override
    public ForwardResult jsonCompletionWithHeaders(UserContext ctx, ModelOperation operation, String body,
                                                   RouteRequestOptions options, String requestId,
                                                   Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletionWithHeaders(
                ctx, operation, body, options, requestId, requestStartedAt);
    }

    @Override
    public Flux<ServerSentEvent<String>> chatCompletionStream(UserContext ctx, String body,
                                                              String requestId, Instant requestStartedAt) {
        return streamOrchestrator.chatCompletionStream(ctx, body, requestId, requestStartedAt);
    }

    @Override
    public StreamForwardResult chatCompletionStreamWithHeaders(UserContext ctx, String body,
                                                               RouteRequestOptions options,
                                                               String requestId, Instant requestStartedAt) {
        return streamOrchestrator.chatCompletionStreamWithHeaders(ctx, body, options, requestId, requestStartedAt);
    }

    @Override
    public Flux<ServerSentEvent<String>> playgroundChatStream(UserContext ctx, Long serviceId,
                                                              List<ChatMessage> messages,
                                                              String requestId, Instant requestStartedAt) {
        return streamOrchestrator.playgroundChatStream(ctx, serviceId, messages, Map.of(), requestId, requestStartedAt);
    }

    @Override
    public Flux<ServerSentEvent<String>> playgroundChatStream(UserContext ctx, Long serviceId,
                                                              List<ChatMessage> messages,
                                                              Map<String, Object> parameters,
                                                              String requestId, Instant requestStartedAt) {
        return streamOrchestrator.playgroundChatStream(ctx, serviceId, messages, parameters, requestId, requestStartedAt);
    }

    @Override
    public PlaygroundAutoStreamResult playgroundAutoChatStream(UserContext ctx, String routeAlias,
                                                               List<ChatMessage> messages,
                                                               Map<String, Object> parameters,
                                                               String requestId, Instant requestStartedAt) {
        return streamOrchestrator.playgroundAutoChatStream(
                ctx, routeAlias, messages, parameters, requestId, requestStartedAt);
    }

    @Override
    public Flux<ServerSentEvent<String>> responsesStream(UserContext ctx, String body,
                                                         String requestId, Instant requestStartedAt) {
        return streamOrchestrator.responsesStream(ctx, body, requestId, requestStartedAt);
    }

    @Override
    public StreamForwardResult responsesStreamWithHeaders(UserContext ctx, String body,
                                                          RouteRequestOptions options,
                                                          String requestId, Instant requestStartedAt) {
        return streamOrchestrator.responsesStreamWithHeaders(ctx, body, options, requestId, requestStartedAt);
    }

    @Override
    public AdapterExchange.Result media(UserContext ctx, ModelOperation operation, String modelAlias,
                                        AdapterExchange.Request request, String requestId,
                                        Instant requestStartedAt) {
        return mediaOrchestrator.media(ctx, operation, modelAlias, request, requestId, requestStartedAt);
    }

    /**
     * 组合 OpenAI {@code /models} 列表：普通启用服务由独立缓存 Bean {@link OpenAiModelListCacheReader} 提供，
     * {@code auto} 保留别名在外层结合实时全局开关、租户套餐与策略资格动态拼接，杜绝 4 小时陈旧泄露。
     */
    @Override
    public List<String> listModels(Long tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        List<String> baseModels = modelListCacheReader != null
                ? modelListCacheReader.listEnabledServiceNames(tenantId)
                : loadEnabledNamesFallback(tenantId);
        if (smartModelRouter == null || tenantAccess == null) {
            return baseModels;
        }
        try {
            TenantAccessPort.TenantSnapshot tenant = tenantAccess.requireActiveTenant(tenantId);
            List<String> autoAliases = smartModelRouter.listExposedOpenAiAliases(tenantId, tenant);
            if (autoAliases == null || autoAliases.isEmpty()) {
                return baseModels;
            }
            LinkedHashSet<String> merged = new LinkedHashSet<>(autoAliases);
            merged.addAll(baseModels);
            return new ArrayList<>(merged);
        } catch (RuntimeException ignored) {
            return baseModels;
        }
    }

    private List<String> loadEnabledNamesFallback(Long tenantId) {
        return llmServiceMapper.selectList(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getStatus, 1)
                        .eq(LlmServiceDO::getDelFlag, 0))
                .stream()
                .map(LlmServiceDO::getName)
                .distinct()
                .toList();
    }
}
