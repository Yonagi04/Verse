package com.yonagi.verse.modules.skillhub.web.dto;


import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/** 保存本人草稿，不直接影响公开指针。 */
public record SkillDraftSaveReqDTO(
        /** 读取草稿时取得的修订号。 */
        @NotNull @PositiveOrZero Long revision,
        /** 完整的待公开表单。 */
        @NotNull @Valid SkillCreationMetadataDTO metadata) implements SkillFormRequest {}
