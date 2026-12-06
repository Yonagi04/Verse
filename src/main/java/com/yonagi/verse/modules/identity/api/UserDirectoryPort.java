package com.yonagi.verse.modules.identity.api;


import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * 账号域受控目录、行锁与当前租户字段协同端口，隔离所有业务域对 {@code UserMapper} 与 {@code UserDO} 的直接访问。
 */
public interface UserDirectoryPort {

    /** 按用户 ID 查询基础账号资料（不过滤状态/删除标记）。 */
    Optional<UserProfileView> findUser(Long userId);

    /** 查询正常且未注销的用户资料。 */
    Optional<UserProfileView> findActiveUser(Long userId);

    /** 查询未删除的用户资料（{@code del_flag = 0}）。 */
    Optional<UserProfileView> findNotDeletedUser(Long userId);

    /** 批量按用户 ID 查询基础账号资料。 */
    Map<Long, UserProfileView> findUsersByIds(Collection<Long> userIds);

    /** 查询正常且未注销用户的联系方式视图（用于成本告警渠道检查与派发）。 */
    Optional<UserContactView> findActiveUserContact(Long userId);

    /** 按用户 ID 查询联系方式视图（不过滤状态，由调用方按业务语义校验）。 */
    Optional<UserContactView> findUserContact(Long userId);

    /** 对活跃用户加共享锁（{@code FOR SHARE}），用于跨模块创建资源时阻止并发注销。 */
    Optional<UserProfileView> lockActiveUserForShare(Long userId);

    /** 对活跃用户加共享锁并返回联系方式视图（{@code FOR SHARE}），用于外发前复核联系方式哈希。 */
    Optional<UserContactView> lockActiveUserContactForShare(Long userId);

    /** 对活跃用户加排他锁（{@code FOR UPDATE}），用于租户状态变更与个人用量告警写事务。 */
    Optional<UserContactView> lockActiveUserForUpdate(Long userId);

    /** 对资源归属用户加排他锁（{@code FOR UPDATE}），与注销清理串行。 */
    Optional<UserProfileView> lockResourceOwner(Long userId);

    /** 读取用户持久化的当前活跃租户状态。 */
    CurrentTenantState selectCurrentTenantState(Long userId);

    /** 基于旧值 CAS 更新用户当前活跃租户。 */
    int compareAndSetCurrentTenant(Long userId, Long expectedTenantId, Long newTenantId);

    /** 持锁状态下直接更新用户当前活跃租户。 */
    int updateCurrentTenant(Long userId, Long tenantId);

    /** 非持锁路径更新用户最近活跃租户 ID（用于新建租户后立即切换）。 */
    void updateLastActiveTenantId(Long userId, Long tenantId);

    /** 用户退出目标租户时回退至其有效个人租户。 */
    int fallbackCurrentTenant(Long userId, Long closedTenantId);

    /** 租户关闭时集合式回退所有仍停留在关闭租户的用户。 */
    int fallbackUsersFromClosedTenant(Long closedTenantId);

    /** 用户公开基础视图（不含密码和联系方式）。 */
    record UserProfileView(
            /** 用户 ID。 */ Long userId,
            /** 用户名。 */ String username,
            /** 昵称。 */ String nickname,
            /** 头像对象键或 URL。 */ String avatar,
            /** 账号状态。 */ Integer status,
            /** 逻辑删除标志。 */ Integer delFlag,
            /** 最近活跃租户 ID。 */ Long lastActiveTenantId) {

        /** 优先返回非空昵称，否则回退用户名。 */
        public String displayName() {
            return nickname == null || nickname.isBlank() ? username : nickname;
        }
    }

    /** 用户联系方式与状态视图，供告警与个人用量访问策略使用。 */
    record UserContactView(
            /** 用户 ID。 */ Long userId,
            /** 用户名。 */ String username,
            /** 昵称。 */ String nickname,
            /** 加密手机号。 */ String phone,
            /** 手机号哈希。 */ String phoneHash,
            /** 加密邮箱。 */ String email,
            /** 邮箱哈希。 */ String emailHash,
            /** 账号状态。 */ Integer status,
            /** 逻辑删除标志。 */ Integer delFlag,
            /** 最近活跃租户 ID。 */ Long lastActiveTenantId) {

        /** 优先返回非空昵称，否则回退用户名。 */
        public String displayName() {
            return nickname == null || nickname.isBlank() ? username : nickname;
        }
    }
}
