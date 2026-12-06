package com.yonagi.verse.modules.skillhub.domain;

/** SkillVersionStatus的稳定持久化状态。 */
public enum SkillVersionStatusEnum {
    /** 已批准且未封禁。 */
    AVAILABLE,
    /** 停止该版本分发。 */
    BLOCKED;
}
