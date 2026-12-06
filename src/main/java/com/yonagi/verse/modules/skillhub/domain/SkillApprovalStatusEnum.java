package com.yonagi.verse.modules.skillhub.domain;

/** SkillApprovalStatus的稳定持久化状态。 */
public enum SkillApprovalStatusEnum {
    /** 事务内创建单据。 */
    PENDING,
    /** 已作出批准决定。 */
    APPROVED;
}
