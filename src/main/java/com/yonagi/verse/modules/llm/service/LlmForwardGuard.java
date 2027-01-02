package com.yonagi.verse.modules.llm.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.JsonNumbers;
import com.yonagi.verse.modules.llm.api.CostBudgetUnavailableException;
import com.yonagi.verse.modules.llm.api.CostLimitExceededException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.RateLimitContext;
import com.yonagi.verse.modules.llm.domain.RateLimiter;
import com.yonagi.verse.modules.llm.infra.config.LlmRoutingProperties;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * LLM 转发公共前置守卫与上下文构造器：负责租户/模型入参校验、输出 Token 上限校验、
 * 限流上下文构造与安全结算、上游密钥解密及错误归类。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmForwardGuard {

    private final TenantAccessPort tenantAccess;
    private final AesUtil aesUtil;
    private final RateLimiter rateLimiter;
    private volatile LlmRoutingProperties routingProperties = new LlmRoutingProperties();

    @Autowired(required = false)
    public void setRoutingProperties(LlmRoutingProperties routingProperties) {
        if (routingProperties != null) {
            this.routingProperties = routingProperties;
        }
    }

    public TenantSnapshot requireTenant(UserContext ctx) {
        if (ctx == null || ctx.getCurrentTenantId() == null) {
            throw new ClientException(LlmForwardErrorCodeEnum.API_KEY_INVALID);
        }
        return requireActiveTenant(ctx.getCurrentTenantId());
    }

    public TenantSnapshot requireActiveTenant(Long tenantId) {
        return tenantAccess.requireActiveTenant(tenantId);
    }

    public String requireModelAlias(String body) {
        if (!StringUtils.hasText(body)) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        JSONObject json;
        try {
            json = JSON.parseObject(body);
        } catch (RuntimeException e) {
            throw new ClientException("请求体不是合法 JSON 对象", LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
        }
        if (json == null || !(json.get("model") instanceof String model) || !StringUtils.hasText(model)) {
            throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
        }
        return model;
    }

    /** 普通文本生成 API 的输出限额；未配置时保留原请求与上游默认行为。 */
    public String apiOutputBody(LlmServiceDO service, String body, ModelOperation operation) {
        Long limit = service.getMaxOutputTokens();
        if (limit == null || (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES)) {
            return body;
        }
        JSONObject request = JSON.parseObject(body);
        String[] fields = operation == ModelOperation.RESPONSES
                ? new String[] {"max_output_tokens"}
                : new String[] {"max_tokens", "max_completion_tokens"};
        boolean specified = false;
        for (String field : fields) {
            Object value = request.get(field);
            if (value == null) {
                continue;
            }
            specified = true;
            // 同时检查两种 Chat 参数名，避免换字段名绕过 API 限额。
            if (!JsonNumbers.isPositiveInteger(value, limit)) {
                throw new ClientException("参数 " + field + " 必须为正整数且不能超过 API 转发输出上限 " + limit,
                        LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID);
            }
        }
        if (specified) {
            return body;
        }
        request.put(fields[0], limit);
        return request.toJSONString();
    }

    /**
     * 智能路由出站请求体统一净化与输出限额校验（单一权威位置，绝不污染原始入站审计文本）：
     * <ol>
     *     <li>目标 {@code (protocol, provider)} 不在 {@code prompt_cache_key} 透传白名单内时，
     *     以入站 JSON {@code containsKey("prompt_cache_key")} 为唯一条件无条件剥离（无论其值合法与否、也不受 {@code maxOutputTokens == null} 短路影响）；</li>
     *     <li>同步校验并按需注入单模型 API 输出上限字段。</li>
     * </ol>
     */
    public String prepareAutoOutboundBody(LlmServiceDO service,
                                          UpstreamProtocol protocol,
                                          String body,
                                          ModelOperation operation) {
        if (operation != ModelOperation.CHAT_COMPLETIONS && operation != ModelOperation.RESPONSES) {
            return body;
        }
        Long limit = service.getMaxOutputTokens();
        LlmRoutingProperties cfg = this.routingProperties;
        boolean stripPromptCacheKey = cfg == null || !cfg.supportsPromptCacheKey(protocol, service.getProvider());
        if (limit == null && !stripPromptCacheKey) {
            return body;
        }
        JSONObject request = JSON.parseObject(body);
        if (request == null) {
            return body;
        }
        boolean mutated = false;
        if (stripPromptCacheKey && request.containsKey("prompt_cache_key")) {
            request.remove("prompt_cache_key");
            mutated = true;
        }
        if (limit != null) {
            String[] fields = operation == ModelOperation.RESPONSES
                    ? new String[] {"max_output_tokens"}
                    : new String[] {"max_tokens", "max_completion_tokens"};
            boolean specified = false;
            for (String field : fields) {
                Object value = request.get(field);
                if (value == null) {
                    continue;
                }
                specified = true;
                if (!JsonNumbers.isPositiveInteger(value, limit)) {
                    throw new ClientException("参数 " + field + " 必须为正整数且不能超过 API 转发输出上限 " + limit,
                            LlmForwardErrorCodeEnum.OUTPUT_TOKEN_LIMIT_INVALID);
                }
            }
            if (!specified) {
                request.put(fields[0], limit);
                mutated = true;
            }
        }
        return mutated ? request.toJSONString() : body;
    }

    public RateLimitContext buildRateContext(UserContext ctx, TenantSnapshot tenant, LlmServiceDO service) {
        TenantPlanEntitlement entitlement = tenant.entitlement();
        int effectiveTenantRpm = TenantPlanEntitlement.effectiveRateLimit(tenant.rateLimitRpm(), entitlement.maxRpm());
        int effectiveTenantTpm = TenantPlanEntitlement.effectiveRateLimit(tenant.rateLimitTpm(), entitlement.maxTpm());
        Integer apiKeyRpm = ctx.getApiKeyRateLimitRpm() == null ? null
                : Math.min(ctx.getApiKeyRateLimitRpm(), entitlement.maxRpm());
        Integer apiKeyTpm = ctx.getApiKeyRateLimitTpm() == null ? null
                : Math.min(ctx.getApiKeyRateLimitTpm(), entitlement.maxTpm());
        Integer modelRpm = entitlement.modelRateLimitEnabled() && service.getRateLimitRpm() != null
                ? Math.min(service.getRateLimitRpm(), entitlement.maxRpm()) : null;
        Integer modelTpm = entitlement.modelRateLimitEnabled() && service.getRateLimitTpm() != null
                ? Math.min(service.getRateLimitTpm(), entitlement.maxTpm()) : null;
        return RateLimitContext.builder()
                .tenantId(tenant.tenantId())
                .apiKeyId(ctx.getApiKeyId())
                .serviceId(service.getServiceId())
                .tenantRpm(effectiveTenantRpm)
                .tenantTpm(effectiveTenantTpm)
                .apiKeyRpm(apiKeyRpm)
                .apiKeyTpm(apiKeyTpm)
                .modelRpm(modelRpm)
                .modelTpm(modelTpm)
                .build();
    }

    /** 校验当前租户方案是否允许执行指定模型操作与上游协议。 */
    public void requirePlanAllows(TenantSnapshot tenant, ModelOperation operation, UpstreamProtocol protocol) {
        LlmPlanPolicy.requireAllowed(tenant.entitlement(), operation, protocol);
    }

    public ForwardContext buildForwardContext(TenantSnapshot tenant, LlmServiceDO service, String body,
                                              ModelOperation operation, UpstreamProtocol protocol) {
        TenantPlanEntitlement entitlement = tenant.entitlement();
        String realApiKey = service.getApiKey() == null ? null : aesUtil.decrypt(service.getApiKey());
        return ForwardContext.builder()
                .apiUrl(service.getApiUrl())
                .apiKey(realApiKey)
                .modelName(service.getModelName())
                .body(body)
                .operation(operation)
                .protocol(protocol)
                .provider(service.getProvider())
                .providerSettings(service.getProviderSettings())
                .maxUploadBytes(entitlement.maxMediaBytes() > 0 ? entitlement.maxMediaBytes() : null)
                .maxOutputBytes(entitlement.maxMediaBytes() > 0 ? entitlement.maxMediaBytes() : null)
                .maxImageJsonBytes(entitlement.maxImageJsonBytes() > 0 ? entitlement.maxImageJsonBytes() : null)
                .build();
    }

    public ForwardContext buildForwardContext(LlmServiceDO service, String body,
                                              ModelOperation operation, UpstreamProtocol protocol) {
        String realApiKey = service.getApiKey() == null ? null : aesUtil.decrypt(service.getApiKey());
        return ForwardContext.builder()
                .apiUrl(service.getApiUrl())
                .apiKey(realApiKey)
                .modelName(service.getModelName())
                .body(body)
                .operation(operation)
                .protocol(protocol)
                .provider(service.getProvider())
                .providerSettings(service.getProviderSettings())
                .build();
    }

    public void settleRateLimitSafely(RateLimitContext rateCtx, int totalTokens) {
        try {
            rateLimiter.settle(rateCtx, totalTokens);
        } catch (Exception e) {
            // 响应已经由上游成功返回，结算异常只记录告警，避免将成功请求改写为网关失败。
            log.warn("[llm-forward] Token 限流结算失败: tenantId={}, serviceId={}",
                    rateCtx.getTenantId(), rateCtx.getServiceId(), e);
        }
    }

    public String errorCode(Throwable e) {
        if (e instanceof AbstractException original) {
            return original.getErrorCode();
        }
        return LlmForwardErrorCodeEnum.FORWARD_FAILED.code();
    }

    public String failureStage(RuntimeException failure) {
        if (failure instanceof CostLimitExceededException
                || failure instanceof CostBudgetUnavailableException) {
            return "BUDGET_CHECK";
        }
        return "DISPATCH";
    }

    public int safeTokenCount(Long value) {
        if (value == null || value <= 0) {
            return 0;
        }
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : value.intValue();
    }

    public int getInt(JSONObject obj, String key) {
        if (obj == null) {
            return 0;
        }
        try {
            Integer value = obj.getInteger(key);
            return value == null ? 0 : value;
        } catch (RuntimeException ignored) {
            return 0;
        }
    }
}
