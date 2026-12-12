package com.yonagi.verse.modules.identity.infra.projection;

/**
 * 存量用户 Redis 预热游标投影，仅加载布隆过滤器与去重集合所需的最小字段。
 *
 * @param id 自增主键，用于稳定游标翻页
 * @param userId 用户雪花业务 ID
 * @param username 用户名
 * @param phoneHash 手机号查找哈希
 * @param emailHash 邮箱查找哈希
 */
public record UserRedisInitProjection(
        /** 自增主键，用于游标推进。 */
        Long id,
        /** 用户雪花业务 ID。 */
        Long userId,
        /** 用户名。 */
        String username,
        /** 手机号查找哈希。 */
        String phoneHash,
        /** 邮箱查找哈希。 */
        String emailHash
) {
}
