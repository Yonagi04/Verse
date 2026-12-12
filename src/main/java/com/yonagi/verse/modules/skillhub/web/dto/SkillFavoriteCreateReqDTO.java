package com.yonagi.verse.modules.skillhub.web.dto;

import jakarta.validation.constraints.*;

/** 个人收藏请求契约。 */
public record SkillFavoriteCreateReqDTO(
        /** 稳定 Skill 标识。 */ @NotNull @Positive Long skillId,
        /** 目标夹，0 为默认夹。 */ @NotNull @PositiveOrZero Long folderId) implements SkillFormRequest { }
