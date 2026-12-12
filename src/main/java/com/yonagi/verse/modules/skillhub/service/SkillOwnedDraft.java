package com.yonagi.verse.modules.skillhub.service;

import com.yonagi.verse.modules.skillhub.infra.entity.SkillDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDraftDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillPublisherDO;

/** 已通过账号和所有权检查的本域对象，不穿透到HTTP层。 */
record SkillOwnedDraft(SkillPublisherDO publisher, SkillDO skill, SkillDraftDO draft) {
}
