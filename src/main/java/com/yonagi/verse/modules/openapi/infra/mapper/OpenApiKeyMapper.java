package com.yonagi.verse.modules.openapi.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * OpenAPI 密钥表持久化 Mapper（所有查询均显式指定列，禁止 {@code SELECT *}）。
 */
@Mapper
public interface OpenApiKeyMapper extends BaseMapper<OpenApiKeyDO> {

    /** 鉴权缓存未命中时按唯一摘要定位业务 ID（命中 uk_key_hash）。 */
    @Select("SELECT open_api_key_id FROM t_openapi_key WHERE key_hash = #{keyHash}")
    Long selectKeyIdByHash(@Param("keyHash") String keyHash);

    /** 鉴权每次按业务主键实时复核状态、到期时间、权限 Scope 与租户白名单，不信任缓存中的状态。 */
    @Select("SELECT open_api_key_id, user_id, key_prefix, status, expires_at, scopes_json, allowed_tenant_ids_json "
            + "FROM t_openapi_key WHERE open_api_key_id = #{openApiKeyId} AND key_hash = #{keyHash}")
    OpenApiKeyDO selectAuthState(@Param("openApiKeyId") Long openApiKeyId, @Param("keyHash") String keyHash);

    /** 统计单用户当前有效且未过期的 OpenAPI 密钥数（覆盖索引 idx_user_status_expires）。 */
    @Select("SELECT COUNT(*) FROM t_openapi_key WHERE user_id = #{userId} AND status = 1 "
            + "AND (expires_at IS NULL OR expires_at > #{now})")
    long countActiveKeysByUser(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    /** 按业务 ID 与归属用户查询单条密钥状态与权限元数据，用于改名/吊销与 /users/me 实时自检。 */
    @Select("SELECT open_api_key_id, user_id, name, key_prefix, key_suffix, expiry_policy, status, expires_at, "
            + "scopes_json, allowed_tenant_ids_json, last_used_at, last_used_ip, revoked_at, create_time, update_time "
            + "FROM t_openapi_key WHERE open_api_key_id = #{openApiKeyId} AND user_id = #{userId}")
    OpenApiKeyDO selectOwnedKey(@Param("openApiKeyId") Long openApiKeyId, @Param("userId") Long userId);

    /** 仅允许重命名归属本人的有效且未过期密钥。 */
    @Update("UPDATE t_openapi_key SET name = #{name}, update_time = #{updatedAt} "
            + "WHERE open_api_key_id = #{openApiKeyId} AND user_id = #{userId} AND status = 1 "
            + "AND (expires_at IS NULL OR expires_at > #{updatedAt})")
    int renameActiveKey(@Param("openApiKeyId") Long openApiKeyId,
                        @Param("userId") Long userId,
                        @Param("name") String name,
                        @Param("updatedAt") LocalDateTime updatedAt);

    /** 原子吊销归属本人的未吊销密钥（允许对已自然过期密钥归档吊销）。 */
    @Update("UPDATE t_openapi_key SET status = 0, revoked_at = #{revokedAt}, revoke_reason = #{reason}, "
            + "update_time = #{revokedAt} "
            + "WHERE open_api_key_id = #{openApiKeyId} AND user_id = #{userId} AND status = 1")
    int revokeOwnedKey(@Param("openApiKeyId") Long openApiKeyId,
                       @Param("userId") Long userId,
                       @Param("revokedAt") LocalDateTime revokedAt,
                       @Param("reason") String reason);

    /** 账号注销异步清理：幂等批量吊销目标用户全部活跃密钥。 */
    @Update("UPDATE t_openapi_key SET status = 0, revoked_at = #{revokedAt}, revoke_reason = #{reason}, "
            + "update_time = #{revokedAt} "
            + "WHERE user_id = #{userId} AND status = 1")
    int revokeClosedUserKeys(@Param("userId") Long userId,
                             @Param("revokedAt") LocalDateTime revokedAt,
                             @Param("reason") String reason);

    /**
     * 异步条件回写最近使用时间与来源 IP：
     * 显式 {@code update_time = update_time} 避免污染业务配置更新时间，条件更新防异步乱序倒退。
     */
    @Update("UPDATE t_openapi_key SET last_used_at = #{usedAt}, last_used_ip = #{clientIp}, update_time = update_time "
            + "WHERE open_api_key_id = #{openApiKeyId} AND (last_used_at IS NULL OR last_used_at < #{usedAt})")
    int updateLastUsedIfLater(@Param("openApiKeyId") Long openApiKeyId,
                              @Param("usedAt") LocalDateTime usedAt,
                              @Param("clientIp") String clientIp);
}
