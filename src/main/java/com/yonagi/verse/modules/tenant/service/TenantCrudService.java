package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantClosePrepareRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCloseReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoListRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantInfoRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSendNotificationReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantSwitchRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantUpdateReqDTO;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.tenant.api.TenantBudgetInitializer;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

@Service
@Slf4j
public class TenantCrudService {

    private static final String CLOSE_TENANT_WARNING_DESCRIPTION = "关闭租户后将导致该租户下的所有数据无法访问且无法恢复，请谨慎操作。";
    private static final List<String> CLOSE_TENANT_WARNING_TIPS = List.of(
            "所有成员将无法进入该租户",
            "该租户下的所有数据将无法访问且无法恢复",
            "当前租户 API Key 将立即失效",
            "已创建的 LLM 服务不可访问",
            "无法查看该租户下的历史审计记录"
    );

    private final TenantAccessPolicy tenantAccess;
    private final TenantMapper tenantMapper;
    private final TenantBudgetInitializer tenantBudgets;
    private final UserTenantService userTenantService;
    private final UserDirectoryPort userDirectory;
    private final StringRedisTemplate stringRedisTemplate;
    private final JwtUtil jwtUtil;
    private final TenantNotificationPort notificationPort;
    private final TenantValidationHelper validationHelper;
    private final TenantMediaService tenantMediaService;
    private final CurrentTenantStateService currentTenantStateService;
    private final TenantActivityRecorder activityRecorder;
    private final List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners;

    /** 兼容既有 12 参单测构造器。 */
    public TenantCrudService(TenantAccessPolicy tenantAccess,
                             TenantMapper tenantMapper,
                             TenantBudgetInitializer tenantBudgets,
                             UserTenantService userTenantService,
                             UserDirectoryPort userDirectory,
                             StringRedisTemplate stringRedisTemplate,
                             JwtUtil jwtUtil,
                             TenantNotificationPort notificationPort,
                             TenantValidationHelper validationHelper,
                             TenantMediaService tenantMediaService,
                             CurrentTenantStateService currentTenantStateService,
                             TenantActivityRecorder activityRecorder) {
        this(tenantAccess, tenantMapper, tenantBudgets, userTenantService, userDirectory, stringRedisTemplate,
                jwtUtil, notificationPort, validationHelper, tenantMediaService, currentTenantStateService,
                activityRecorder, List.of());
    }

    /** Spring 主构造器，自动装配订阅生命周期同步监听。 */
    @Autowired
    public TenantCrudService(TenantAccessPolicy tenantAccess,
                             TenantMapper tenantMapper,
                             TenantBudgetInitializer tenantBudgets,
                             UserTenantService userTenantService,
                             UserDirectoryPort userDirectory,
                             StringRedisTemplate stringRedisTemplate,
                             JwtUtil jwtUtil,
                             TenantNotificationPort notificationPort,
                             TenantValidationHelper validationHelper,
                             TenantMediaService tenantMediaService,
                             CurrentTenantStateService currentTenantStateService,
                             TenantActivityRecorder activityRecorder,
                             List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners) {
        this.tenantAccess = tenantAccess;
        this.tenantMapper = tenantMapper;
        this.tenantBudgets = tenantBudgets;
        this.userTenantService = userTenantService;
        this.userDirectory = userDirectory;
        this.stringRedisTemplate = stringRedisTemplate;
        this.jwtUtil = jwtUtil;
        this.notificationPort = notificationPort;
        this.validationHelper = validationHelper;
        this.tenantMediaService = tenantMediaService;
        this.currentTenantStateService = currentTenantStateService;
        this.activityRecorder = activityRecorder;
        this.subscriptionLifecycleListeners = subscriptionLifecycleListeners == null
                ? List.of() : List.copyOf(subscriptionLifecycleListeners);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public List<Long> lockOwnedTenantsForAccountClosure(Long userId) {
        // 最终注销低频且要求实时；按现有所有者索引读取候选，逐个主键加锁避免锁序不一致。
        List<Long> locked = new ArrayList<>();
        for (Long tenantId : tenantMapper.selectOwnedTenantIdsForClosure(userId).stream().distinct().sorted().toList()) {
            if (tenantMapper.lockOwnedTenantForClosure(userId, tenantId) != null) {
                locked.add(tenantId);
            }
        }
        return locked;
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void validateAccountClosureTenantLocks(Long userId, List<Long> lockedTenantIds) {
        // 不缓存所有权；获取用户锁前可能有新租户提交，不能在用户锁后补拿租户锁。
        if (!lockedTenantIds.containsAll(tenantMapper.selectOwnedTenantIdsForClosure(userId))) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSURE_TENANTS_CHANGED);
        }
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void deleteClosedUsersLockedTenants(Long userId, List<Long> lockedTenantIds) {
        for (Long tenantId : lockedTenantIds.stream().distinct().sorted().toList()) {
            tenantMapper.deleteClosedUsersLockedTenant(userId, tenantId);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteClosedUsersPersonalAndSoleMemberTenants(Long userId) {
        tenantMapper.deleteClosedUsersPersonalAndSoleMemberTenants(userId);
    }

    @Value("${verse.frontend-baseurl}")
    private String frontendBaseUrl;

    @Value("${verse.tenant.max-notification-send-per-day:10}")
    private Integer maxNotificationSendPerDay;

    @QueryCached(name = "TenantCrudServiceImpl.listTenants", keyPrefix = TENANT_LIST_KEY, seconds = HOURS_4, access = NoQueryAccess.class,
            tables = {"t_user", "t_tenant", "t_user_tenant"})
    public List<TenantInfoListRespDTO> listTenants(Long userId) {
        Long currentTenantId = currentTenantStateService.resolveCurrentTenant(userId).getTenantId();
        List<UserTenantDO> userTenants = userTenantService.getUserTenantList(userId, Boolean.FALSE, 10L);
        if (userTenants.isEmpty()) {
            return List.of();
        }

        List<Long> tenantIds = userTenants.stream()
                .map(UserTenantDO::getTenantId)
                .toList();

        Map<Long, TenantDO> tenantMap = tenantMapper.selectList(
                Wrappers.lambdaQuery(TenantDO.class)
                        .in(TenantDO::getTenantId, tenantIds))
                .stream()
                .collect(Collectors.toMap(TenantDO::getTenantId, t -> t));
        return userTenants.stream()
                .map(ut -> {
                    TenantDO tenant = tenantMap.get(ut.getTenantId());
                    TenantInfoListRespDTO dto = new TenantInfoListRespDTO();
                    dto.setTenantId(ut.getTenantId());
                    dto.setName(tenant != null ? tenant.getName() : null);
                    dto.setType(tenant != null ? tenant.getType() : null);
                    dto.setPlanTier(tenant != null
                            ? TenantPlanPolicy.effectiveTier(tenant.getType(), tenant.getPlanTier()).name()
                            : TenantPlanTier.FREE.name());
                    dto.setRole(ut.getRole());
                    dto.setCurrent(ut.getTenantId().equals(currentTenantId));
                    dto.setJoinedAt(ut.getJoinedAt());
                    dto.setLastAccessedAt(ut.getLastAccessedAt());
                    dto.setFavorite(Boolean.TRUE.equals(ut.getFavorite()));
                    dto.setPinned(Boolean.TRUE.equals(ut.getPinned()));
                    return dto;
                })
                .toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean createTenant(Long userId, TenantCreateReqDTO requestParam) {
        if (userDirectory.lockActiveUserForUpdate(userId).isEmpty()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        Long joinedTenantCount = userTenantService.getUserJoinedTenantCount(userId);
        if (joinedTenantCount >= 10) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_COUNT_EXCEEDS);
        }
        long ownedFreeTeamCount = tenantMapper.countOwnedFreeTeamTenants(userId);
        if (ownedFreeTeamCount >= TenantPlanPolicy.MAX_OWNED_FREE_TEAM_TENANTS) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_FREE_TEAM_LIMIT_EXCEEDED);
        }

        String tenantName = requestParam.getName();
        Long tenantId = doCreateTenant(userId, tenantName, "TEAM", requestParam.getDescription());

        userDirectory.updateLastActiveTenantId(userId, tenantId);
        return Boolean.TRUE;
    }

    public Long createPersonalTenant(Long userId, String tenantName) {
        return doCreateTenant(userId, tenantName, "PERSONAL", null);
    }

    public Long getPersonalTenantId(Long userId) {
        TenantDO tenantDO = tenantMapper.selectOne(
                Wrappers.lambdaQuery(TenantDO.class)
                        .eq(TenantDO::getOwnerId, userId)
                        .eq(TenantDO::getType, "PERSONAL")
                        .eq(TenantDO::getStatus, 1)
                        .eq(TenantDO::getDelFlag, 0));
        return tenantDO != null ? tenantDO.getTenantId() : null;
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean updateTenant(Long userId, Long tenantId, TenantUpdateReqDTO requestParam) {
        if (tenantId == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_ID_IS_NULL);
        }
        Boolean isJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!isJoinedTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        TenantDO before = tenantMapper.selectActiveTenantForUpdate(tenantId);
        LambdaUpdateWrapper<TenantDO> updateWrapper = Wrappers.lambdaUpdate(TenantDO.class)
                .eq(TenantDO::getTenantId, tenantId)
                .eq(TenantDO::getStatus, 1)
                .eq(TenantDO::getDelFlag, 0)
                .set(TenantDO::getName, requestParam.getName());
        if (StrUtil.isNotBlank(requestParam.getDescription())) {
            updateWrapper.set(TenantDO::getDescription, StrUtil.trimToNull(requestParam.getDescription()));
        } else if (requestParam.getDescription() != null) {
            updateWrapper.set(TenantDO::getDescription, null);
        }

        boolean profileChanged = before != null && (!java.util.Objects.equals(before.getName(), requestParam.getName())
                || requestParam.getDescription() != null && !java.util.Objects.equals(before.getDescription(), StrUtil.trimToNull(requestParam.getDescription())));
        if (profileChanged) updateWrapper.set(TenantDO::getSettingsVersion, Math.addExact(before.getSettingsVersion(), 1));
        int update = tenantMapper.update(updateWrapper);
        if (update < 1) {
            log.error("Update tenant failed, tenantId: {}, userId: {}", tenantId, userId);
            throw new ServerException(TenantErrorCodeEnum.TENANT_UPDATE_ERROR);
        }
        List<String> changed = new ArrayList<>();
        if (before != null && !java.util.Objects.equals(before.getName(), requestParam.getName())) changed.add("name");
        if (before != null && !java.util.Objects.equals(before.getDescription(), StrUtil.trimToNull(requestParam.getDescription()))) changed.add("description");
        if (!changed.isEmpty()) activityRecorder.record(tenantId,
                TenantActivityDraft.of(TenantActivityType.TENANT_PROFILE_UPDATED).actor(userId)
                        .target(TenantActivityTargetType.TENANT, tenantId, requestParam.getName()).detail("changedFields", changed));
        String cacheKey = RedisKeyConstant.TENANT_INFO_KEY + tenantId;
        stringRedisTemplate.delete(cacheKey);
        return Boolean.TRUE;
    }

    @QueryCached(name = "TenantCrudServiceImpl.getTenantInfo", keyPrefix = TENANT_INFO_KEY, seconds = HOURS_4, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant"})
    public TenantInfoRespDTO getTenantInfo(Long userId, Long tenantId) {
        TenantDO tenantDO = tenantAccess.activeTenant(tenantId);
        UserTenantDO membership = tenantAccess.membership(userId, tenantId);
        // 完整响应由统一查询切面缓存，实时权限由命中前校验保护。
        TenantInfoRespDTO resp = new TenantInfoRespDTO();
        BeanUtil.copyProperties(tenantDO, resp);
        resp.setPlanTier(TenantPlanPolicy.effectiveTier(tenantDO.getType(), tenantDO.getPlanTier()).name());
        resp.setLogoUrl(tenantMediaService.resolveUrl(tenantDO.getLogo()));
        resp.setBannerUrl(tenantMediaService.resolveUrl(tenantDO.getBanner()));

        // 角色和成员数是动态数据，不写入租户公共缓存，避免不同用户之间串角色。
        resp.setRole(membership.getRole());
        resp.setMemberCount(userTenantService.countActiveMembers(tenantId));
        return resp;
    }

    public TenantClosePrepareRespDTO prepareCloseTenant(Long userId, Long tenantId) {
        validationHelper.validateTenantTeamActive(tenantId, TenantErrorCodeEnum.TENANT_CAN_NOT_CLOSE);
        Boolean isJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!isJoinedTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        if (!RoleEnum.SUPER_ADMIN.name().equals(
                userTenantService.getRoleByUserIdAndTenantId(userId, tenantId))) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }

        TenantClosePrepareRespDTO respDTO = new TenantClosePrepareRespDTO();
        respDTO.setWarningDescription(CLOSE_TENANT_WARNING_DESCRIPTION);
        respDTO.setWarningTips(CLOSE_TENANT_WARNING_TIPS);

        String token = jwtUtil.generateCloseTenantToken(tenantId, userId, 5 * 60 * 1000L);
        Date expiresAt = new Date(System.currentTimeMillis() + 5 * 60 * 1000L);
        respDTO.setDisableToken(token);
        respDTO.setTokenExpireTime(expiresAt);

        String cacheKey = RedisKeyConstant.TENANT_CLOSE_TOKEN_KEY + tenantId + "-" + userId;
        stringRedisTemplate.opsForValue().set(cacheKey, token, 5, TimeUnit.MINUTES);

        return respDTO;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean closeTenant(Long userId, Long tenantId, TenantCloseReqDTO requestParam) {
        String disableToken = requestParam.getDisableToken();
        String cacheKey = RedisKeyConstant.TENANT_CLOSE_TOKEN_KEY + tenantId + "-" + userId;
        String cachedToken = stringRedisTemplate.opsForValue().get(cacheKey);
        if (cachedToken == null || !cachedToken.equals(disableToken)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CLOSE_TOKEN_EXPIRED);
        }
        boolean validateResult = jwtUtil.validateToken(disableToken);
        if (!validateResult) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CLOSE_TOKEN_EXPIRED);
        }

        TenantDO tenantDO = validationHelper.validateTenantTeamActive(tenantId, TenantErrorCodeEnum.TENANT_CAN_NOT_CLOSE);
        String confirmText = requestParam.getConfirmText();
        if (!tenantDO.getName().equals(confirmText)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NAME_ERROR);
        }

        // 状态服务在同一事务中执行目标租户角色复核、固定锁序停用和集合式回退。
        tenantDO = currentTenantStateService.closeTenantAndFallback(userId, tenantId);
        for (TenantSubscriptionLifecyclePort listener : subscriptionLifecycleListeners) {
            if (listener != null) {
                listener.onTenantClosedInTx(tenantId);
            }
        }
        activityRecorder.record(tenantId,
                TenantActivityDraft.of(TenantActivityType.TENANT_DISABLED).actor(userId)
                        .target(TenantActivityTargetType.TENANT, tenantId, tenantDO.getName()));
        List<UserTenantDO> userTenants = userTenantService.listActiveMembers(tenantId);
        List<String> deleteKeys = userTenants.stream()
                .map(ut -> RedisKeyConstant.USER_TENANT_RELATION_KEY + ut.getUserId() + ":" + tenantId)
                .toList();
        stringRedisTemplate.delete(deleteKeys);

        String tenantCacheKey = RedisKeyConstant.TENANT_INFO_KEY + tenantId;
        stringRedisTemplate.delete(tenantCacheKey);

        List<Long> recipientIds = userTenants.stream()
                .map(UserTenantDO::getUserId).toList();
        notificationPort.publishNotification(
                tenantId, "SYSTEM", "CRITICAL",
                "租户已停用",
                "您所在的租户「" + tenantDO.getName() + "」已被管理员停用",
                null, recipientIds);

        return Boolean.TRUE;
    }

    @Transactional(rollbackFor = Exception.class)
    public TenantSwitchRespDTO switchTenant(Long userId, Long tenantId) {
        var state = currentTenantStateService.switchTenant(userId, tenantId);
        // 最近访问时间变更后清理关系缓存，下一次读取获得新快照。
        stringRedisTemplate.delete(RedisKeyConstant.USER_TENANT_RELATION_KEY + userId + ":" + tenantId);
        TenantSwitchRespDTO resp = new TenantSwitchRespDTO();
        resp.setName(state.name());
        resp.setTenantId(state.tenantId());
        resp.setType(state.type());
        resp.setPlanTier(state.planTier());
        resp.setRole(state.role());
        return resp;
    }

    public Boolean sendNotificationInTenant(Long userId, Long tenantId, TenantSendNotificationReqDTO requestParam) {
        TenantDO tenantDO = validationHelper.validateTenantTeamActive(tenantId, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        Boolean isJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!isJoinedTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenantDO.getType(), tenantDO.getPlanTier());
        if (entitlement.maxNotificationsPerDay() <= 0) {
            throw new ClientException("当前方案不支持租户群发通知，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        int effectiveDailyLimit = maxNotificationSendPerDay == null
                ? entitlement.maxNotificationsPerDay()
                : Math.min(maxNotificationSendPerDay, entitlement.maxNotificationsPerDay());
        Integer receiverType = requestParam.getReceiverType();
        List<Long> receiverIdList = new ArrayList<>();
        if (receiverType == 1) {
            receiverIdList = userTenantService.getTenantAllMembers(tenantId).stream().map(UserTenantDO::getUserId).toList();
        } else if (receiverType == 2) {
            receiverIdList = userTenantService.getTenantMembers(tenantId).stream().map(UserTenantDO::getUserId).toList();
        } else if (receiverType == 3) {
            receiverIdList = userTenantService.getTenantAdmins(tenantId).stream().map(UserTenantDO::getUserId).toList();
        }

        notificationPort.sendAnnouncementSync(tenantId, requestParam.getSeverity(),
                requestParam.getTitle(), requestParam.getContent(), userId, receiverIdList, effectiveDailyLimit);
        return Boolean.TRUE;
    }

    private Long doCreateTenant(Long userId, String name, String type, String description) {
        Long tenantId = SnowflakeIdUtil.nextId();
        TenantDO tenantDO = new TenantDO();
        tenantDO.setTenantId(tenantId);
        tenantDO.setName(name);
        tenantDO.setType(type);
        tenantDO.setPlanTier(TenantPlanTier.FREE.name());
        tenantDO.setPlanVersion(0L);
        tenantDO.setOwnerId(userId);
        tenantDO.setDescription(description);
        tenantDO.setStatus(1);
        tenantDO.setSettingsVersion(0L);
        int tenantInserted = tenantMapper.insert(tenantDO);
        if (tenantInserted < 1) {
            log.error("Create tenant failed, tenantName: {}, type: {}, userId: {}", name, type, userId);
            throw new ServerException(TenantErrorCodeEnum.TENANT_CREATE_ERROR);
        }

        tenantBudgets.createBudgetLedger(tenantId);
        Boolean createUserTenantResult = userTenantService.createUserTenant(userId, tenantId, RoleEnum.SUPER_ADMIN.name());
        if (createUserTenantResult.equals(Boolean.FALSE)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_CREATE_ERROR);
        }
        return tenantId;
    }

    private Date getStartOfToday() {
        return Date.from(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant());
    }
}
