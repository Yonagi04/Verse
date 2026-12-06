package com.yonagi.verse.modules.tenant.infra.projection;

/**
 * 租户管理员联系方式统计投影。
 */
public record AdministratorContactsProjection(
        /** 管理员总数。 */ int total,
        /** 缺失手机号的管理员数量。 */ long missingPhoneCount,
        /** 缺失邮箱的管理员数量。 */ long missingEmailCount) {
}
