package com.yonagi.verse.modules.apikey.service;

import cn.hutool.crypto.digest.DigestUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.cache.QueryCacheDependencies;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.security.ApiKeyAuthPort;
import com.yonagi.verse.modules.apikey.infra.entity.ApiKeyDO;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** API Key 实时鉴权与使用时间登记实现；缓存仅定位主键，有效性每次实时复核。 */
@Component
@RequiredArgsConstructor
@QueryCacheDependencies({"t_api_key"})
public class ApiKeyAuthenticator implements ApiKeyAuthPort {

    private final QueryCache queryCache;
    private final ApiKeyMapper apiKeyMapper;
    private final ApiKeyUsageRecorder apiKeyUsageRecorder;

    @Override
    public AuthenticatedApiKey authenticateAndRecordUsage(String rawToken) {
        ApiKeyDO apiKey = loadApiKey(rawToken);
        if (apiKey == null || !isKeyValid(apiKey)) {
            return null;
        }
        // 合法 Key 每次通过鉴权后异步更新最近使用时间，不等待模型响应或计费事件。
        apiKeyUsageRecorder.record(apiKey.getApiKeyId(), new Date());
        return new AuthenticatedApiKey(
                apiKey.getApiKeyId(),
                apiKey.getUserId(),
                apiKey.getTenantId(),
                apiKey.getRateLimitRpm(),
                apiKey.getRateLimitTpm());
    }

    private ApiKeyDO loadApiKey(String token) {
        String hash = DigestUtil.sha256Hex(token);
        Long id = queryCache.read("api-key-id", RedisKeyConstant.API_KEY_AUTH_ID_KEY, hash, Long.class,
                List.of("t_api_key"), TimeUnit.SECONDS.toMillis(QueryCacheTtl.HOURS_4), () -> {
                    ApiKeyDO key = apiKeyMapper.selectOne(Wrappers.lambdaQuery(ApiKeyDO.class)
                            .select(ApiKeyDO::getApiKeyId)
                            .eq(ApiKeyDO::getApiKey, hash));
                    return key == null ? null : key.getApiKeyId();
                });
        if (id == null) {
            return null;
        }
        // 即使缓存失效链路异常，撤销、过期、限流与租户归属也以这次实时查询为准。
        return queryCache.check(() -> apiKeyMapper.selectAuthState(id, hash));
    }

    private boolean isKeyValid(ApiKeyDO apiKey) {
        if (!Integer.valueOf(1).equals(apiKey.getStatus())) {
            return false;
        }
        Date expiresAt = apiKey.getExpiresAt();
        return expiresAt == null || expiresAt.after(new Date());
    }
}
