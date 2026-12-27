package com.yonagi.verse.modules.openapi.service;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 鉴权通过后异步回写 OpenAPI Key 最近使用时间与来源 IP。
 *
 * <p>通过有界 Guava 30 秒内存防抖 + 独立有界线程池 + 条件 SQL 更新，
 * 避免高频请求对 {@code t_openapi_key} 产生行锁争用或阻塞业务主链路。</p>
 */
@Slf4j
@Component
public class OpenApiKeyUsageRecorder {

    private static final int MAX_DEBOUNCE_ENTRIES = 10_000;
    private static final long DEBOUNCE_SECONDS = 30L;

    private final OpenApiKeyMapper openApiKeyMapper;
    private final TaskExecutor executor;
    private final Cache<Long, Boolean> debounceCache = CacheBuilder.newBuilder()
            .maximumSize(MAX_DEBOUNCE_ENTRIES)
            .expireAfterWrite(DEBOUNCE_SECONDS, TimeUnit.SECONDS)
            .build();

    public OpenApiKeyUsageRecorder(OpenApiKeyMapper openApiKeyMapper,
                                   @Qualifier("openApiKeyUsageExecutor") TaskExecutor executor) {
        this.openApiKeyMapper = openApiKeyMapper;
        this.executor = executor;
    }

    /**
     * 在超过防抖窗口时提交异步更新任务；任何异常均局部降级，绝不影响主请求。
     *
     * @param openApiKeyId OpenAPI Key 业务 ID
     * @param usedAt       鉴权通过时间（上海时间）
     * @param clientIp     已清洗的客户端来源 IP（<= 64 字符）
     */
    public void record(Long openApiKeyId, LocalDateTime usedAt, String clientIp) {
        if (openApiKeyId == null || usedAt == null) {
            return;
        }
        if (debounceCache.asMap().putIfAbsent(openApiKeyId, Boolean.TRUE) != null) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    openApiKeyMapper.updateLastUsedIfLater(openApiKeyId, usedAt, clientIp);
                } catch (Exception ex) {
                    log.warn("[openapi-key] 最近使用信息回写失败: keyId={}, type={}",
                            openApiKeyId, ex.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException ex) {
            log.warn("[openapi-key] 最近使用异步任务提交失败: keyId={}, type={}",
                    openApiKeyId, ex.getClass().getSimpleName());
        }
    }
}
