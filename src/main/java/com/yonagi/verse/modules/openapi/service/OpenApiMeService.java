package com.yonagi.verse.modules.openapi.service;

import com.yonagi.verse.common.convention.errorcode.OpenApiGatewayErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.web.OpenApiTimestamps;
import com.yonagi.verse.modules.identity.api.UserMaskedProfilePort;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyScopeCodec;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import com.yonagi.verse.modules.openapi.web.openapi.dto.OpenApiMeRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

/**
 * OpenAPI 当前主体脱敏资料与密钥实时自检服务。
 */
@Service
@RequiredArgsConstructor
public class OpenApiMeService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final UserMaskedProfilePort userMaskedProfilePort;
    private final OpenApiKeyMapper openApiKeyMapper;
    private final OpenApiKeyGenerator keyGenerator;
    private Clock clock = Clock.system(SHANGHAI);

    /** 供单测注入固定时钟。 */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * 实时复核当前 OpenAPI 密钥仍有效且未过期，并组装脱敏用户资料与密钥自检视图。
     *
     * @param userId       当前认证用户 ID
     * @param openApiKeyId 当前认证 OpenAPI Key ID
     * @return 脱敏身份与密钥自检视图
     */
    public OpenApiMeRespDTO inspectCurrentIdentity(Long userId, Long openApiKeyId) {
        if (userId == null || openApiKeyId == null) {
            throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID);
        }
        OpenApiKeyDO key = openApiKeyMapper.selectOwnedKey(openApiKeyId, userId);
        if (key == null || !Integer.valueOf(OpenApiKeyStatusEnum.STORED_ACTIVE).equals(key.getStatus())) {
            throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (key.getExpiresAt() != null && !key.getExpiresAt().isAfter(now)) {
            throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_KEY_EXPIRED);
        }
        Optional<OpenApiKeyScopeCodec.DecodedAuthPermissions> authCheck =
                OpenApiKeyScopeCodec.decodeForAuth(key.getScopesJson(), key.getAllowedTenantIdsJson());
        if (authCheck.isEmpty()) {
            throw new ClientException(OpenApiGatewayErrorCode.OPENAPI_KEY_INVALID);
        }
        OpenApiKeyScopeCodec.DecodedViewPermissions viewPermissions =
                OpenApiKeyScopeCodec.decodeForView(key.getScopesJson(), key.getAllowedTenantIdsJson(), openApiKeyId);

        UserMaskedProfilePort.MaskedUserProfileView profile = userMaskedProfilePort.getMaskedProfile(userId);
        OpenApiMeRespDTO.UserView userView = new OpenApiMeRespDTO.UserView(
                profile.userId() == null ? null : String.valueOf(profile.userId()),
                profile.username(),
                profile.nickname(),
                profile.maskedEmail(),
                profile.maskedPhone(),
                profile.avatar(),
                profile.bio(),
                profile.region(),
                profile.timezone());

        OpenApiMeRespDTO.ApiKeyView keyView = new OpenApiMeRespDTO.ApiKeyView(
                String.valueOf(key.getOpenApiKeyId()),
                key.getName(),
                keyGenerator.mask(key.getKeyPrefix(), key.getKeySuffix()),
                key.getExpiryPolicy(),
                OpenApiKeyStatusEnum.ACTIVE.name(),
                OpenApiTimestamps.format(key.getExpiresAt()),
                OpenApiTimestamps.format(key.getCreateTime()),
                viewPermissions.scopes(),
                viewPermissions.allowedTenantIds(),
                viewPermissions.legacyFullAccess());

        return new OpenApiMeRespDTO(userView, keyView);
    }
}
