package com.yonagi.verse.modules.openapi.infra.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * OpenAPI 开放平台运行配置属性。
 */
@Data
@Component
@Validated
@ConfigurationProperties(prefix = "verse.openapi")
public class OpenApiProperties {

    /** 开放平台总开关，关闭后全部 /openapi/** 请求返回 503。 */
    private boolean enabled = true;

    /** 密钥生命周期配置。 */
    @Valid
    private Key key = new Key();

    /** 单 Key 分桶限流配置。 */
    @Valid
    private RateLimit rateLimit = new RateLimit();

    @Data
    public static class Key {

        /** 单用户允许同时持有的活跃且未过期 OpenAPI 密钥上限。 */
        @Min(1)
        @Max(200)
        private int maxActivePerUser = 20;
    }

    @Data
    public static class RateLimit {

        /** 单 OpenAPI Key 每窗口最大读请求数（GET/HEAD/OPTIONS）。 */
        @Min(1)
        private int readRpm = 120;

        /** 单 OpenAPI Key 每窗口最大写请求数（POST/PUT/PATCH/DELETE）。 */
        @Min(1)
        private int writeRpm = 60;

        /** 固定限流时间窗口长度（秒）。 */
        @Min(1)
        private int windowSeconds = 60;
    }
}
