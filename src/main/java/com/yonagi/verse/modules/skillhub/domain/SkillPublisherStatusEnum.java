package com.yonagi.verse.modules.skillhub.domain;

/** SkillPublisherStatus的稳定持久化状态。 */
public enum SkillPublisherStatusEnum {
    /** 账号可发布。 */
    ACTIVE,
    /** 已冻结账号公开分发。 */
    CLOSED;
}
