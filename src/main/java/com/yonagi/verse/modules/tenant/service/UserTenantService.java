package com.yonagi.verse.modules.tenant.service;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.UserTenantErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/07/25 10:41
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserTenantService {

    private final UserTenantMapper userTenantMapper;
    private final StringRedisTemplate stringRedisTemplate;

    public List<String> listUntransferredTeamTenantNames(Long userId) {
        if (userId == null) {
            throw new ClientException(UserTenantErrorCodeEnum.USER_ID_IS_NULL);
        }
        // 角色和成员变化影响交接要求，低频索引查询不缓存，保证注销校验读取最新状态。
        return userTenantMapper.selectUntransferredTeamTenantNames(userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void leaveClosedUsersTenants(Long userId) {
        userTenantMapper.leaveClosedUsersTenants(userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean createUserTenant(Long userId, Long tenantId, String role) {
        if (userId == null) {
            throw new ClientException(UserTenantErrorCodeEnum.USER_ID_IS_NULL);
        }
        if (tenantId == null) {
            throw new ClientException(UserTenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        if (userTenantMapper.lockActiveJoiningTenant(tenantId) == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        }
        if (userTenantMapper.lockActiveJoiningUser(userId) == null) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        // 查询是否已经有用户-租户联系（曾经离开过，后来重新加入），如果有就更新角色、加入日期、离开日期
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNotNull(UserTenantDO::getLeftAt);
        UserTenantDO lastLeftUserTenant = userTenantMapper.selectOne(queryWrapper);
        if (lastLeftUserTenant != null) {
            LambdaUpdateWrapper<UserTenantDO> updateWrapper = Wrappers.lambdaUpdate(UserTenantDO.class)
                    .eq(UserTenantDO::getUserId, userId)
                    .eq(UserTenantDO::getTenantId, tenantId)
                    .set(UserTenantDO::getLeftAt, null)
                    .set(UserTenantDO::getRole, role)
                    .set(UserTenantDO::getFavorite, false)
                    .set(UserTenantDO::getPinned, false)
                    .set(UserTenantDO::getJoinedAt, new Date());
            int update = userTenantMapper.update(updateWrapper);
            if (update < 1) {
                log.error("Update exist user-tenant failed: userId {} tenantId {}", userId, tenantId);
                throw new ServerException(UserTenantErrorCodeEnum.USER_TENANT_CREATE_FAILED);
            }
            return Boolean.TRUE;
        }

        UserTenantDO userTenantDO = new UserTenantDO();
        userTenantDO.setTenantId(tenantId);
        userTenantDO.setUserId(userId);
        userTenantDO.setRole(role);
        userTenantDO.setJoinedAt(new Date());
        userTenantDO.setFavorite(false);
        userTenantDO.setPinned(false);
        int userTenantInserted = userTenantMapper.insert(userTenantDO);
        if (userTenantInserted < 1) {
            log.error("Failed to create user-tenant association for userId: {}, tenantId: {}", userId, tenantId);
            throw new ServerException(UserTenantErrorCodeEnum.USER_TENANT_CREATE_FAILED);
        }

        return Boolean.TRUE;
    }

    public String getRoleByUserIdAndTenantId(Long userId, Long tenantId) {
        if (userId == null) {
            throw new ClientException(UserTenantErrorCodeEnum.USER_ID_IS_NULL);
        }
        if (tenantId == null) {
            throw new ClientException(UserTenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }

        // 授权读取不复用旧成员关系，角色撤销须及时生效。
        UserTenantDO userTenantDO = userTenantMapper.selectOne(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId).eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0"));
        if (userTenantDO == null) {
            log.warn("User-Tenant association not found for userId: {}, tenantId: {}", userId, tenantId);
            throw new ServerException(UserTenantErrorCodeEnum.USER_TENANT_RELATION_NOT_EXIST);
        }

        return userTenantDO.getRole();
    }

    public Long getUserJoinedTenantCount(Long userId) {
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0");
        return userTenantMapper.selectCount(queryWrapper);
    }

    public List<UserTenantDO> getUserTenantList(Long userId, Boolean isAsc, Long limit) {
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0")
                .orderBy(true, isAsc, UserTenantDO::getLastAccessedAt);
        Page<UserTenantDO> page = new Page<>(1, limit);
        return userTenantMapper.selectPage(page, queryWrapper).getRecords();
    }

    /** OpenAPI 无状态租户列表查询：按加入时间与租户 ID 稳定倒序，不依赖前端切换时间戳。 */
    public List<UserTenantDO> listActiveMembershipsForOpenApi(Long userId, long limit) {
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0")
                .orderByDesc(UserTenantDO::getJoinedAt)
                .orderByDesc(UserTenantDO::getTenantId);
        Page<UserTenantDO> page = new Page<>(1, limit);
        return userTenantMapper.selectPage(page, queryWrapper).getRecords();
    }

    public Boolean isUserJoinedTenant(Long userId, Long tenantId) {
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0");
        return userTenantMapper.exists(queryWrapper);
    }

    public void switchTenant(Long userId, Long tenantId) {
        LambdaUpdateWrapper<UserTenantDO> updateWrapper = Wrappers.lambdaUpdate(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .set(UserTenantDO::getLastAccessedAt, new Date());
        int update = userTenantMapper.update(updateWrapper);
        if (update < 1) {
            log.error("Failed to switch tenant for userId: {}, tenantId: {} in User Tenant Table", userId, tenantId);
            throw new ServerException(TenantErrorCodeEnum.TENANT_SWITCH_ERROR);
        }

        // 更新完成后删除缓存
        String userTenantCacheKey = RedisKeyConstant.USER_TENANT_RELATION_KEY + userId + ":" + tenantId;
        stringRedisTemplate.delete(userTenantCacheKey);
    }

    public void updateUserRole(Long userId, Long tenantId, String originRole, String targetRole) {
        LambdaUpdateWrapper<UserTenantDO> updateWrapper = Wrappers.lambdaUpdate(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .eq(UserTenantDO::getTenantId, tenantId)
                .eq(UserTenantDO::getRole, originRole)
                .isNull(UserTenantDO::getLeftAt)
                .set(UserTenantDO::getRole, targetRole);
        int update = userTenantMapper.update(updateWrapper);
        if (update < 1) {
            throw new ServerException(UserTenantErrorCodeEnum.USER_TENANT_ROLE_UPDATE_FAILED);
        }

        // 更新完成后删除缓存
        String userTenantCacheKey = RedisKeyConstant.USER_TENANT_RELATION_KEY + userId + ":" + tenantId;
        stringRedisTemplate.delete(userTenantCacheKey);
    }

    public void removeUser(Long userId, Long tenantId) {
        LambdaUpdateWrapper<UserTenantDO> updateWrapper = Wrappers.lambdaUpdate(UserTenantDO.class)
                .eq(UserTenantDO::getUserId, userId)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .set(UserTenantDO::getLeftAt, new Date());
        updateWrapper.set(UserTenantDO::getFavorite, false)
                .set(UserTenantDO::getPinned, false);
        int update = userTenantMapper.update(updateWrapper);
        if (update < 1) {
            throw new ServerException(UserTenantErrorCodeEnum.USER_REMOVE_FAILED);
        }

        // 删除缓存
        String cacheKey = RedisKeyConstant.USER_TENANT_RELATION_KEY + userId + ":" + tenantId;
        stringRedisTemplate.delete(cacheKey);
    }

    public List<UserTenantDO> getTenantAdmins(Long tenantId) {
        // 查询租户管理员and超级管理员列表
        LambdaQueryWrapper<UserTenantDO> queryWrapper = Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .in(UserTenantDO::getRole, "ADMIN", "SUPER_ADMIN")
                .exists("SELECT 1 FROM t_tenant WHERE t_tenant.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0");
        return userTenantMapper.selectList(queryWrapper);
    }

    public List<UserTenantDO> getTenantAllMembers(Long tenantId) {
        // 查询租户所有成员
        return userTenantMapper.selectList(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .exists("SELECT 1 FROM t_tenant t WHERE t.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0"));
    }

    public List<UserTenantDO> getTenantMembers(Long tenantId) {
        // 查询租户下的MEMBER
        return userTenantMapper.selectList(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .eq(UserTenantDO::getRole, RoleEnum.MEMBER.name())
                .exists("SELECT 1 FROM t_tenant t WHERE t.tenant_id = t_user_tenant.tenant_id AND status = 1 AND del_flag = 0"));
    }

    public long countActiveMembers(Long tenantId) {
        return userTenantMapper.selectCount(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt));
    }

    /** 统计租户内当前活跃的额外管理员（ADMIN，不含 SUPER_ADMIN）数量。 */
    public long countActiveAdmins(Long tenantId) {
        return userTenantMapper.selectCount(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .eq(UserTenantDO::getRole, RoleEnum.ADMIN.name())
                .isNull(UserTenantDO::getLeftAt));
    }

    public List<UserTenantDO> listActiveMembers(Long tenantId) {
        return userTenantMapper.selectList(Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt));
    }

    public Page<UserTenantDO> pageActiveMembers(Long tenantId, int pageNum, int pageSize) {
        return userTenantMapper.selectPage(new Page<>(pageNum, pageSize), Wrappers.lambdaQuery(UserTenantDO.class)
                .eq(UserTenantDO::getTenantId, tenantId)
                .isNull(UserTenantDO::getLeftAt)
                .orderByAsc(UserTenantDO::getJoinedAt));
    }
}
