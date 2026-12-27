package com.yonagi.verse.modules.tenant.api;

import java.util.List;
import java.util.Optional;

/**
 * 租户成员关系、限流配置及管理员联系方式只读查询端口，供用量、模型、预算、演练场等下游域使用。
 */
public interface TenantMembershipPort {

    /** 判断用户是否已加入指定租户且未退出。 */
    boolean isUserJoinedTenant(Long userId, Long tenantId);

    /** 查询用户在租户内的当前角色。 */
    String getRoleByUserIdAndTenantId(Long userId, Long tenantId);

    /** 列出租户内全部未退出成员的用户 ID。 */
    List<Long> listActiveMemberUserIds(Long tenantId);

    /** 列出租户内全部未退出且账号状态正常（未注销）的管理员及超级管理员用户 ID。 */
    default List<Long> listActiveAdminUserIds(Long tenantId) {
        return List.of();
    }

    /** 列出指定用户当前有效加入且启用中（未停用、未删除）的全部租户 ID（不截断，用于 OpenAPI 白名单归属核验）。 */
    default List<Long> listActiveTenantIdsByUser(Long userId) {
        return List.of();
    }

    /** 读取指定用户的有效成员关系快照。 */
    Optional<TenantAccessPort.TenantMembershipSnapshot> findActiveMembership(Long userId, Long tenantId);

    /** 校验并读取租户只读快照（未删除、可选是否要求启用）。 */
    Optional<TenantAccessPort.TenantSnapshot> findTenant(Long tenantId, boolean activeOnly);

    /** 统计租户启用管理员的联系方式完备度。 */
    AdministratorContactsSummary administratorContacts(Long tenantId);

    /** 查询单个收件人在租户内的有效角色（同时要求账号正常未注销）。 */
    String recipientRole(Long tenantId, Long userId);

    /** 租户管理员联系方式完备统计。 */
    record AdministratorContactsSummary(
            /** 管理员总数。 */ int total,
            /** 缺失手机号的管理员数量。 */ long missingPhoneCount,
            /** 缺失邮箱的管理员数量。 */ long missingEmailCount) {
    }
}
