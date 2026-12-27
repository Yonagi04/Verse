package com.yonagi.verse.modules.openapi.web.openapi;

import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.web.OpenApiErrorResolution;
import com.yonagi.verse.common.web.OpenApiErrorStatusContributor;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 账号域并发注销/停用错误码（{@code B000200}）的 OpenAPI 状态码贡献者。
 *
 * <p>在 OpenAPI 场景中，{@link UserErrorCodeEnum#USER_NOT_EXIST} 仅会在归属调用者账号于
 * 过滤器与业务层之间并发注销/停用时抛出，统一脱敏映射为 {@code 401 A002301}。</p>
 */
@Component
public class OpenApiIdentityErrorStatusContributor implements OpenApiErrorStatusContributor {

    private static final OpenApiErrorResolution MASKED_KEY_INVALID = OpenApiErrorResolution.of(
            HttpStatus.UNAUTHORIZED,
            OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.code(),
            OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID.message());

    @Override
    public Optional<OpenApiErrorResolution> resolve(String errorCode, String message) {
        if (UserErrorCodeEnum.USER_NOT_EXIST.code().equals(errorCode)) {
            return Optional.of(MASKED_KEY_INVALID);
        }
        return Optional.empty();
    }
}
