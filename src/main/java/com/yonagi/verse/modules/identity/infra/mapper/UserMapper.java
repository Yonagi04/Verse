package com.yonagi.verse.modules.identity.infra.mapper;

import org.apache.ibatis.annotations.Mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.projection.UserRedisInitProjection;
import com.yonagi.verse.modules.identity.api.CurrentTenantState;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;
import java.util.List;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/05/18 19:40
 */

@Mapper
public interface UserMapper extends BaseMapper<UserDO> {

    /** 启动预热按自增主键游标分页读取有效用户的最小字段。 */
    @Select("""
            SELECT id, user_id AS userId, username, phone_hash AS phoneHash, email_hash AS emailHash
            FROM t_user
            WHERE del_flag = 0 AND id > #{afterId}
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<UserRedisInitProjection> selectRedisInitBatch(@Param("afterId") long afterId,
                                                       @Param("limit") int limit);

    /** 用量写入和注销清理共用用户行锁；注销后不允许统计重新落库。 */
    @Select("SELECT user_id,status,del_flag FROM t_user WHERE user_id=#{userId} FOR UPDATE")
    UserDO lockResourceOwner(@Param("userId") Long userId);

    @Select("SELECT user_id,status,del_flag,resource_cleanup_at FROM t_user WHERE user_id=#{userId}")
    UserDO selectCleanupState(@Param("userId") Long userId);

    /** 有界补齐历史已注销用户的首次清理事件。 */
    @Select("""
            SELECT u.user_id FROM t_user u
            WHERE u.status=2 AND u.del_flag=1 AND u.resource_cleanup_at IS NULL AND u.user_id>#{afterUserId}
              AND NOT EXISTS (SELECT o.event_id FROM t_domain_event_outbox o
                              WHERE o.event_id=CONCAT('user-closed-',u.user_id))
            ORDER BY u.user_id LIMIT #{limit}
            """)
    List<Long> selectUnscheduledClosedUsers(@Param("limit") int limit, @Param("afterUserId") Long afterUserId);

    @Update("UPDATE t_user SET resource_cleanup_at=#{now},last_active_tenant_id=NULL "
            + "WHERE user_id=#{userId} AND status=2 AND del_flag=1 AND resource_cleanup_at IS NULL")
    int completeResourceCleanup(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    /** 查询用户保存值及其对应的有效当前租户。 */
    @Select("""
            SELECT u.last_active_tenant_id AS storedTenantId,
                   t.tenant_id AS tenantId, t.name, t.type, ut.role
            FROM t_user u
            LEFT JOIN t_tenant t
              ON t.tenant_id = u.last_active_tenant_id
             AND t.status = 1 AND t.del_flag = 0
            LEFT JOIN t_user_tenant ut
              ON ut.user_id = u.user_id AND ut.tenant_id = t.tenant_id
             AND ut.left_at IS NULL
             AND ut.role IN ('SUPER_ADMIN', 'ADMIN', 'MEMBER')
            WHERE u.user_id = #{userId} AND u.status = 1 AND u.del_flag = 0
            """)
    CurrentTenantState selectCurrentTenantState(@Param("userId") Long userId);

    /** 锁定用户行，固定租户状态变更的最后加锁顺序。 */
    @Select("SELECT * FROM t_user WHERE user_id = #{userId} AND status = 1 AND del_flag = 0 FOR UPDATE")
    UserDO selectActiveUserForUpdate(@Param("userId") Long userId);

    /** 创建资源只需阻止账号注销；与权限当前读统一使用共享锁，避免并发锁升级。 */
    @Select("""
            SELECT id, user_id, username, nickname, password, email, email_hash, phone, phone_hash,
                   avatar, bio, region, timezone, status, last_active_tenant_id, cancel_time,
                   resource_cleanup_at, create_time, update_time, del_flag
            FROM t_user WHERE user_id = #{userId} AND status = 1 AND del_flag = 0 FOR SHARE
            """)
    UserDO selectActiveUserForShare(@Param("userId") Long userId);

    /** 基于旧值执行 compare-and-set，避免自动修复覆盖并发切换。 */
    @Update("""
            <script>
            UPDATE t_user SET last_active_tenant_id = #{newTenantId}
            WHERE user_id = #{userId} AND status = 1 AND del_flag = 0
            <choose>
              <when test="expectedTenantId == null">AND last_active_tenant_id IS NULL</when>
              <otherwise>AND last_active_tenant_id = #{expectedTenantId}</otherwise>
            </choose>
            </script>
            """)
    int compareAndSetCurrentTenant(@Param("userId") Long userId,
                                   @Param("expectedTenantId") Long expectedTenantId,
                                   @Param("newTenantId") Long newTenantId);

    /** 在持有用户行锁时写入当前租户。 */
    @Update("UPDATE t_user SET last_active_tenant_id = #{tenantId} WHERE user_id = #{userId} AND status = 1 AND del_flag = 0")
    int updateCurrentTenant(@Param("userId") Long userId, @Param("tenantId") Long tenantId);

    /** 仅在目标仍为当前租户时回退单个用户。 */
    @Update("""
            UPDATE t_user u
            SET u.last_active_tenant_id = (
                SELECT fallback.tenant_id FROM (
                    SELECT t.tenant_id
                    FROM t_tenant t
                    JOIN t_user_tenant ut ON ut.tenant_id = t.tenant_id
                    WHERE ut.user_id = #{userId} AND ut.left_at IS NULL
                      AND ut.role IN ('SUPER_ADMIN', 'ADMIN', 'MEMBER')
                      AND t.owner_id = #{userId} AND t.type = 'PERSONAL'
                      AND t.status = 1 AND t.del_flag = 0
                    ORDER BY t.tenant_id LIMIT 1
                ) fallback
            )
            WHERE u.user_id = #{userId} AND u.last_active_tenant_id = #{closedTenantId}
              AND u.status = 1 AND u.del_flag = 0
            """)
    int fallbackCurrentTenant(@Param("userId") Long userId,
                              @Param("closedTenantId") Long closedTenantId);

    /** 租户关闭时集合式回退所有仍受影响的用户。 */
    @Update("""
            UPDATE t_user u
            LEFT JOIN (
                SELECT ut.user_id, MIN(t.tenant_id) AS tenant_id
                FROM t_user_tenant ut
                JOIN t_tenant t ON t.tenant_id = ut.tenant_id
                WHERE ut.left_at IS NULL
                  AND ut.role IN ('SUPER_ADMIN', 'ADMIN', 'MEMBER')
                  AND t.type = 'PERSONAL' AND t.status = 1 AND t.del_flag = 0
                GROUP BY ut.user_id
            ) fallback ON fallback.user_id = u.user_id
            SET u.last_active_tenant_id = fallback.tenant_id
            WHERE u.last_active_tenant_id = #{closedTenantId}
              AND u.status = 1 AND u.del_flag = 0
            """)
    int fallbackUsersFromClosedTenant(@Param("closedTenantId") Long closedTenantId);

}
