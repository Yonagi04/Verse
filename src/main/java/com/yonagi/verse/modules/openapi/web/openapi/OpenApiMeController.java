package com.yonagi.verse.modules.openapi.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.openapi.service.OpenApiMeService;
import com.yonagi.verse.modules.openapi.web.openapi.dto.OpenApiMeRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 开放平台当前身份与密钥自检控制器（第三阶段接口 #1）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/users")
@RequiredArgsConstructor
public class OpenApiMeController {

    private final OpenApiMeService openApiMeService;

    /** 查询当前认证用户的脱敏资料与本 OpenAPI 密钥的实时权限元数据（支持任意租户白名单密钥自检）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.IDENTITY_READ, tenantScope = OpenApiTenantScopeMode.KEY_SELF)
    @GetMapping("/me")
    public Result<OpenApiMeRespDTO> getCurrentIdentity(@CurrentUser UserContext context) {
        return Results.success(openApiMeService.inspectCurrentIdentity(
                context.getUserId(), context.getOpenApiKeyId()));
    }
}
