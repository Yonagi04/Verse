package com.yonagi.verse.modules.skillhub.service;

import com.yonagi.verse.modules.skillhub.infra.entity.SkillDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillPublisherDO;

/** 已取得统一锁序并验证归属的Skill资源。 */
record SkillOwnedResource(SkillPublisherDO publisher, SkillDO skill) {
}
