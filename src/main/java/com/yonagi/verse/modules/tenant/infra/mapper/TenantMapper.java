package com.yonagi.verse.modules.tenant.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Options;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 租户 Mapper
 *
 * @author Yonagi
 * @date 2026/07/11
 */
@Mapper
public interface TenantMapper extends BaseMapper<TenantDO> {

    @Select("SELECT COUNT(*) AS total,COALESCE(SUM(u.phone IS NULL OR u.phone=''),0) AS missingPhoneCount,"
            + "COALESCE(SUM(u.email IS NULL OR u.email=''),0) AS missingEmailCount FROM t_user u JOIN t_user_tenant m ON m.user_id=u.user_id "
            + "WHERE m.tenant_id=#{tenantId} AND m.left_at IS NULL AND u.status=1 AND u.del_flag=0 AND m.role IN ('ADMIN','SUPER_ADMIN')")
    com.yonagi.verse.modules.tenant.infra.projection.AdministratorContactsProjection administratorContacts(@Param("tenantId") Long tenantId);
    @Select("SELECT m.role FROM t_user_tenant m JOIN t_user u ON u.user_id=m.user_id "
            + "WHERE m.tenant_id=#{tenantId} AND m.user_id=#{userId} AND m.left_at IS NULL AND u.status=1 AND u.del_flag=0 LIMIT 1")
    String recipientRole(@Param("tenantId") Long tenantId, @Param("userId") Long userId);

    /** 列出租户内全部未退出且账号状态正常（未注销）的管理员及超级管理员用户 ID。 */
    @Select("SELECT m.user_id FROM t_user_tenant m JOIN t_user u ON u.user_id = m.user_id "
            + "WHERE m.tenant_id = #{tenantId} AND m.left_at IS NULL AND m.role IN ('ADMIN', 'SUPER_ADMIN') "
            + "AND u.status = 1 AND u.del_flag = 0 ORDER BY m.user_id ASC")
    List<Long> selectActiveAdminUserIds(@Param("tenantId") Long tenantId);

    /** 所有者与超级管理员在同一事务中交接，旧所有者不匹配时拒绝写入。 */
    @Update("""
            UPDATE t_tenant SET owner_id = #{targetId}
            WHERE tenant_id = #{tenantId} AND owner_id = #{operatorId}
              AND type = 'TEAM' AND status = 1 AND del_flag = 0
            """)
    int transferOwner(@Param("tenantId") Long tenantId,
                      @Param("operatorId") Long operatorId, @Param("targetId") Long targetId);

    /** 两次复核之间可能有其他事务提交，不能复用 MyBatis 会话内的旧候选集合。 */
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT tenant_id FROM t_tenant WHERE owner_id=#{userId} AND type IN ('PERSONAL','TEAM') "
            + "AND (status<>0 OR del_flag<>1) ORDER BY tenant_id")
    List<Long> selectOwnedTenantIdsForClosure(@Param("userId") Long userId);

    /** 按主键锁定并复核所有权，调用方按租户 ID 顺序获取锁。 */
    @Select("SELECT tenant_id FROM t_tenant FORCE INDEX (uk_tenant_id) WHERE tenant_id=#{tenantId} AND owner_id=#{userId} "
            + "AND type IN ('PERSONAL','TEAM') AND (status<>0 OR del_flag<>1) FOR UPDATE")
    Long lockOwnedTenantForClosure(@Param("userId") Long userId, @Param("tenantId") Long tenantId);

    /** 同步注销只更新提前锁定的租户，按唯一键定位，不能在用户锁后扫描并锁住其他租户。 */
    @Update("""
            UPDATE t_tenant t FORCE INDEX (uk_tenant_id) SET status=0,del_flag=1
            WHERE t.tenant_id=#{tenantId} AND t.owner_id=#{userId} AND (t.status<>0 OR t.del_flag<>1)
              AND (t.type='PERSONAL' OR (t.type='TEAM' AND NOT EXISTS (
                  SELECT 1 FROM t_user_tenant m
                  WHERE m.tenant_id=t.tenant_id AND m.user_id<>#{userId} AND m.left_at IS NULL
              )))
              AND EXISTS (SELECT 1 FROM t_user WHERE user_id=#{userId} AND status=2 AND del_flag=1)
            """)
    int deleteClosedUsersLockedTenant(@Param("userId") Long userId, @Param("tenantId") Long tenantId);

    /** 排除注销用户后仍有未退出成员的团队必须保留，兼容成员退出清理已经完成的重试。 */
    @Update("""
            UPDATE t_tenant t SET status=0,del_flag=1
            WHERE t.owner_id=#{userId} AND (t.status<>0 OR t.del_flag<>1)
              AND (t.type='PERSONAL' OR (t.type='TEAM' AND NOT EXISTS (
                  SELECT 1 FROM t_user_tenant m
                  WHERE m.tenant_id=t.tenant_id AND m.user_id<>#{userId} AND m.left_at IS NULL
              )))
              AND EXISTS (SELECT 1 FROM t_user WHERE user_id=#{userId} AND status=2 AND del_flag=1)
            """)
    int deleteClosedUsersPersonalAndSoleMemberTenants(@Param("userId") Long userId);

    /** 锁定启用租户行，作为租户状态写事务的第一把锁。 */
    @Select("SELECT * FROM t_tenant WHERE tenant_id = #{tenantId} AND status = 1 AND del_flag = 0 FOR UPDATE")
    TenantDO selectActiveTenantForUpdate(@Param("tenantId") Long tenantId);

    /** 权限读取先锁租户，与租户状态写入互斥，再按用户、成员顺序获取共享锁。 */
    @Select("SELECT * FROM t_tenant WHERE tenant_id = #{tenantId} AND status = 1 AND del_flag = 0 FOR SHARE")
    TenantDO selectActiveTenantForShare(@Param("tenantId") Long tenantId);

    /** 在持有租户行锁时停用租户。 */
    @Update("UPDATE t_tenant SET status = 0 WHERE tenant_id = #{tenantId} AND status = 1 AND del_flag = 0")
    int disableTenant(@Param("tenantId") Long tenantId);

    /** 统计指定用户当前作为所有者持有的活跃免费版团队租户数（走覆盖索引 idx_owner_type_plan_status）。 */
    @Select("SELECT COUNT(*) FROM t_tenant WHERE owner_id = #{ownerId} AND type = 'TEAM' "
            + "AND plan_tier = 'FREE' AND status = 1 AND del_flag = 0")
    long countOwnedFreeTeamTenants(@Param("ownerId") Long ownerId);

    /** 按乐观版本号原子升级团队租户套餐等级（免支付直连升级清空原付费到期日与宽限期，防止后续误降级）。 */
    @Update("UPDATE t_tenant SET plan_tier = #{targetPlan}, plan_version = #{nextVersion}, "
            + "plan_updated_at = #{updatedAt}, plan_expire_at = NULL, plan_grace_until = NULL "
            + "WHERE tenant_id = #{tenantId} AND plan_version = #{expectedVersion} "
            + "AND type = 'TEAM' AND status = 1 AND del_flag = 0")
    int upgradePlan(@Param("tenantId") Long tenantId,
                    @Param("expectedVersion") Long expectedVersion,
                    @Param("nextVersion") Long nextVersion,
                    @Param("targetPlan") String targetPlan,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * 锁定指定租户行用于付费履约（不过滤 status/del_flag，保证先查幂等账本避免误判已履约单）。
     */
    @Select("SELECT id, tenant_id, settings_version, name, type, plan_tier, plan_version, plan_updated_at, "
            + "plan_expire_at, plan_grace_until, owner_id, status, del_flag "
            + "FROM t_tenant WHERE tenant_id = #{tenantId} FOR UPDATE")
    TenantDO selectTenantForFulfillmentUpdate(@Param("tenantId") Long tenantId);

    /** 按乐观版本号原子更新团队租户套餐等级与到期时间，并同事务清空扣款失败宽限期。 */
    @Update("UPDATE t_tenant SET plan_tier = #{targetPlan}, plan_version = #{nextVersion}, "
            + "plan_updated_at = #{updatedAt}, plan_expire_at = #{expireAt}, plan_grace_until = NULL "
            + "WHERE tenant_id = #{tenantId} AND plan_version = #{expectedVersion} "
            + "AND type = 'TEAM' AND status = 1 AND del_flag = 0")
    int upgradePlanWithExpireAt(@Param("tenantId") Long tenantId,
                                @Param("expectedVersion") Long expectedVersion,
                                @Param("nextVersion") Long nextVersion,
                                @Param("targetPlan") String targetPlan,
                                @Param("updatedAt") LocalDateTime updatedAt,
                                @Param("expireAt") LocalDateTime expireAt);

    /** 同步或清空团队租户的自动续费扣款失败宽限截止时间（非空写入强制校验当前为有到期日的付费团队租户）。 */
    @Update("UPDATE t_tenant SET plan_grace_until = #{graceUntil} "
            + "WHERE tenant_id = #{tenantId} AND type = 'TEAM' AND status = 1 AND del_flag = 0 "
            + "AND (#{graceUntil} IS NULL OR (plan_tier <> 'FREE' AND plan_expire_at IS NOT NULL))")
    int updatePlanGraceUntil(@Param("tenantId") Long tenantId,
                             @Param("graceUntil") LocalDateTime graceUntil);

    /** 自愈同步租户套餐到期时间（持锁仅向上延长，并同步清理过期的脏宽限截止时间）。 */
    @Update("UPDATE t_tenant SET plan_expire_at = #{expireAt}, plan_grace_until = NULL "
            + "WHERE tenant_id = #{tenantId} AND plan_version = #{expectedVersion} "
            + "AND type = 'TEAM' AND status = 1 AND del_flag = 0")
    int syncPlanExpireAt(@Param("tenantId") Long tenantId,
                         @Param("expectedVersion") Long expectedVersion,
                         @Param("expireAt") LocalDateTime expireAt);

    /** 读取指定团队租户当前的套餐到期时间。 */
    @Select("SELECT plan_expire_at FROM t_tenant "
            + "WHERE tenant_id = #{tenantId} AND type = 'TEAM' AND status = 1 AND del_flag = 0 LIMIT 1")
    LocalDateTime selectPlanExpireAt(@Param("tenantId") Long tenantId);

    /** 首页扫描达到有效到期截止时间的付费团队租户（走 idx_tenant_plan_effective_expire，零 filesort）。 */
    @Select("SELECT id, tenant_id, name, type, plan_tier, plan_version, plan_expire_at, plan_grace_until, "
            + "owner_id, status, del_flag "
            + "FROM t_tenant WHERE type = 'TEAM' AND status = 1 AND del_flag = 0 "
            + "AND plan_effective_expire_at IS NOT NULL AND plan_effective_expire_at <= #{cutoff} "
            + "ORDER BY plan_effective_expire_at ASC, tenant_id ASC LIMIT #{limit}")
    List<TenantDO> selectDueForExpirationFirstPage(@Param("cutoff") LocalDateTime cutoff,
                                                   @Param("limit") int limit);

    /** MySQL 8 行值键集游标分页扫描到期付费团队租户（紧致范围、零 filesort、零队头饥饿）。 */
    @Select("SELECT id, tenant_id, name, type, plan_tier, plan_version, plan_expire_at, plan_grace_until, "
            + "owner_id, status, del_flag "
            + "FROM t_tenant WHERE type = 'TEAM' AND status = 1 AND del_flag = 0 "
            + "AND plan_effective_expire_at IS NOT NULL "
            + "AND plan_effective_expire_at >= #{cursorExpireAt} AND plan_effective_expire_at <= #{cutoff} "
            + "AND (plan_effective_expire_at, tenant_id) > (#{cursorExpireAt}, #{cursorTenantId}) "
            + "ORDER BY plan_effective_expire_at ASC, tenant_id ASC LIMIT #{limit}")
    List<TenantDO> selectDueForExpirationAfterCursor(@Param("cutoff") LocalDateTime cutoff,
                                                     @Param("cursorExpireAt") LocalDateTime cursorExpireAt,
                                                     @Param("cursorTenantId") Long cursorTenantId,
                                                     @Param("limit") int limit);

    /** 原子 CAS 将到期付费团队租户降级至免费版（强守卫 plan_effective_expire_at <= cutoff，清空到期与宽限时间）。 */
    @Update("UPDATE t_tenant SET plan_tier = 'FREE', plan_version = #{nextVersion}, "
            + "plan_updated_at = #{updatedAt}, plan_expire_at = NULL, plan_grace_until = NULL "
            + "WHERE tenant_id = #{tenantId} AND plan_version = #{expectedVersion} "
            + "AND type = 'TEAM' AND status = 1 AND del_flag = 0 AND plan_tier <> 'FREE' "
            + "AND plan_effective_expire_at IS NOT NULL AND plan_effective_expire_at <= #{cutoff}")
    int downgradeExpiredTenant(@Param("tenantId") Long tenantId,
                               @Param("expectedVersion") Long expectedVersion,
                               @Param("nextVersion") Long nextVersion,
                               @Param("cutoff") LocalDateTime cutoff,
                               @Param("updatedAt") LocalDateTime updatedAt);
}
