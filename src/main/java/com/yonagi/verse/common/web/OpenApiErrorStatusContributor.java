package com.yonagi.verse.common.web;

import java.util.Optional;

/**
 * 业务模块向 OpenAPI 错误映射器注册领域错误码 HTTP 状态语义的 SPI。
 *
 * <p>位于 {@code common.web}，使 {@code common} 无需反向依赖任何业务模块的错误码枚举，
 * 严格满足 Modular Monolith 无环与底座纯洁性规则。</p>
 */
public interface OpenApiErrorStatusContributor {

    /**
     * 尝试解析指定错误码在开放平台上的 HTTP 状态码与对外错误契约。
     *
     * @param errorCode 业务异常错误码
     * @param message   原始异常消息
     * @return 命中本域错误码时返回解析结果，否则返回 {@link Optional#empty()}
     */
    Optional<OpenApiErrorResolution> resolve(String errorCode, String message);
}
