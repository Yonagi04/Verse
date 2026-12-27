package com.yonagi.verse.modules.identity.infra.adapter;

import com.yonagi.verse.modules.identity.api.UserMaskedProfilePort;
import com.yonagi.verse.modules.identity.service.UserProfileService;
import com.yonagi.verse.modules.identity.web.dto.UserRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * {@link UserMaskedProfilePort} 适配器，经 Spring AOP 代理复用 {@link UserProfileService#getCurrentUser(Long, boolean)}
 * 的既有查询缓存与脱敏逻辑，始终强制 {@code mask = true}。
 */
@Component
@RequiredArgsConstructor
public class UserMaskedProfileAdapter implements UserMaskedProfilePort {

    private final UserProfileService userProfileService;

    @Override
    public MaskedUserProfileView getMaskedProfile(Long userId) {
        UserRespDTO profile = userProfileService.getCurrentUser(userId, true);
        return new MaskedUserProfileView(
                profile.getUserId(),
                profile.getUsername(),
                profile.getNickname(),
                profile.getEmail(),
                profile.getPhone(),
                profile.getAvatar(),
                profile.getBio(),
                profile.getRegion(),
                profile.getTimezone());
    }
}
