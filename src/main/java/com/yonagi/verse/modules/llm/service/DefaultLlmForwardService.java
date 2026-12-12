package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.api.ChatMessage;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import lombok.RequiredArgsConstructor;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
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

    @Override
    public String chatCompletion(UserContext ctx, String body, String requestId, Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletion(ctx, ModelOperation.CHAT_COMPLETIONS, body, requestId, requestStartedAt);
    }

    @Override
    public void preflight(UserContext ctx, ModelOperation operation, String body) {
        jsonOrchestrator.preflight(ctx, operation, body);
    }

    @Override
    public String jsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                 String requestId, Instant requestStartedAt) {
        return jsonOrchestrator.jsonCompletion(ctx, operation, body, requestId, requestStartedAt);
    }

    @Override
    public Flux<ServerSentEvent<String>> chatCompletionStream(UserContext ctx, String body,
                                                              String requestId, Instant requestStartedAt) {
        return streamOrchestrator.chatCompletionStream(ctx, body, requestId, requestStartedAt);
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
    public Flux<ServerSentEvent<String>> responsesStream(UserContext ctx, String body,
                                                         String requestId, Instant requestStartedAt) {
        return streamOrchestrator.responsesStream(ctx, body, requestId, requestStartedAt);
    }

    @Override
    public AdapterExchange.Result media(UserContext ctx, ModelOperation operation, String modelAlias,
                                        AdapterExchange.Request request, String requestId,
                                        Instant requestStartedAt) {
        return mediaOrchestrator.media(ctx, operation, modelAlias, request, requestId, requestStartedAt);
    }

    @Override
    @QueryCached(name = "LlmForwardServiceImpl.listModels",
            keyPrefix = RedisKeyConstant.LLM_SERVICE_OPENAI_MODELS_KEY,
            seconds = QueryCacheTtl.HOURS_4,
            access = NoQueryAccess.class,
            tables = {"t_llm_service"})
    public List<String> listModels(Long tenantId) {
        if (tenantId == null) {
            return List.of();
        }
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
