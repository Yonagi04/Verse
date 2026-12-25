package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantInviteDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantLeavePrepareRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantLeaveRespDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMembersListRespDTO;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TeamQueryAccess;

import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanPolicy;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantMemberRoleUpdateReqDTO;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import com.yonagi.verse.modules.tenant.api.TenantSubscriptionLifecyclePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

@Service
@Slf4j
public class TenantMembershipService {

    private static final Map<String, String> ROLE_DISPLAY_MAP = Map.of(
            "SUPER_ADMIN", "超级管理员",
            "ADMIN", "管理员",
            "MEMBER", "成员"
    );

    private static final String LEAVE_TENANT_WARNING_DESCRIPTION = "离开租户后将导致该租户下的所有数据无法访问，请谨慎操作。";
    private static final List<String> LEAVE_TENANT_WARNING_TIPS = List.of(
            "离开租户后将无法访问该租户下的所有数据",
            "离开租户后将无法访问该租户下的所有 LLM 服务",
            "离开租户后将无法访问该租户下的所有历史审计记录",
            "离开租户后将无法访问该租户下的所有 API Key",
            "您可以重新加入该租户，但需要管理员重新邀请您"
    );

    private final TenantAccessPolicy tenantAccess;
    private final UserTenantService userTenantService;
    private final UserDirectoryPort userDirectory;
    private final TenantMapper tenantMapper;
    private final TenantValidationHelper validationHelper;
    private final TenantNotificationPort notificationService;
    private final TenantInviteService inviteService;
    private final TenantApprovalService approvalService;
    private final CurrentTenantStateService currentTenantStateService;
    private final StringRedisTemplate stringRedisTemplate;
    private final TenantActivityRecorder activityRecorder;
    private final List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners;

    /** 兼容既有 11 参单测构造器。 */
    public TenantMembershipService(TenantAccessPolicy tenantAccess,
                                   UserTenantService userTenantService,
                                   UserDirectoryPort userDirectory,
                                   TenantMapper tenantMapper,
                                   TenantValidationHelper validationHelper,
                                   TenantNotificationPort notificationService,
                                   TenantInviteService inviteService,
                                   TenantApprovalService approvalService,
                                   CurrentTenantStateService currentTenantStateService,
                                   StringRedisTemplate stringRedisTemplate,
                                   TenantActivityRecorder activityRecorder) {
        this(tenantAccess, userTenantService, userDirectory, tenantMapper, validationHelper, notificationService,
                inviteService, approvalService, currentTenantStateService, stringRedisTemplate, activityRecorder,
                List.of());
    }

    /** Spring 主构造器，自动装配订阅生命周期同步监听。 */
    @Autowired
    public TenantMembershipService(TenantAccessPolicy tenantAccess,
                                   UserTenantService userTenantService,
                                   UserDirectoryPort userDirectory,
                                   TenantMapper tenantMapper,
                                   TenantValidationHelper validationHelper,
                                   TenantNotificationPort notificationService,
                                   TenantInviteService inviteService,
                                   TenantApprovalService approvalService,
                                   CurrentTenantStateService currentTenantStateService,
                                   StringRedisTemplate stringRedisTemplate,
                                   TenantActivityRecorder activityRecorder,
                                   List<TenantSubscriptionLifecyclePort> subscriptionLifecycleListeners) {
        this.tenantAccess = tenantAccess;
        this.userTenantService = userTenantService;
        this.userDirectory = userDirectory;
        this.tenantMapper = tenantMapper;
        this.validationHelper = validationHelper;
        this.notificationService = notificationService;
        this.inviteService = inviteService;
        this.approvalService = approvalService;
        this.currentTenantStateService = currentTenantStateService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.activityRecorder = activityRecorder;
        this.subscriptionLifecycleListeners = subscriptionLifecycleListeners == null
                ? List.of() : List.copyOf(subscriptionLifecycleListeners);
    }

    public TenantLeavePrepareRespDTO prepareLeaveTenant(Long userId, Long tenantId) {
        validationHelper.validateTenantTeamActive(tenantId, TenantErrorCodeEnum.PERSONAL_TENANT_CAN_NOT_LEAVE);
        Boolean isUserJoinTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!isUserJoinTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        return new TenantLeavePrepareRespDTO(LEAVE_TENANT_WARNING_DESCRIPTION, LEAVE_TENANT_WARNING_TIPS);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantLeaveRespDTO leaveTenant(Long userId, Long tenantId) {
        validationHelper.validateTenantTeamActive(tenantId, TenantErrorCodeEnum.PERSONAL_TENANT_CAN_NOT_LEAVE);
        Boolean isUserJoinTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!isUserJoinTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        String role = userTenantService.getRoleByUserIdAndTenantId(userId, tenantId);
        if (RoleEnum.SUPER_ADMIN.name().equals(role)) {
            throw new ClientException(TenantErrorCodeEnum.SUPER_ADMIN_LEAVE_TENANT_ERROR);
        }
        Long fallbackTenantId = currentTenantStateService.removeMembershipAndFallback(userId, tenantId);
        notifySubscriberAccessRevoked(tenantId, userId, "SUBSCRIBER_LEFT");
        record(tenantId, TenantActivityDraft.of(TenantActivityType.MEMBER_LEFT).actor(userId)
                .target(TenantActivityTargetType.MEMBER, userId, userDisplayName(userId)));
        stringRedisTemplate.delete(RedisKeyConstant.USER_TENANT_RELATION_KEY + userId + ":" + tenantId);
        return new TenantLeaveRespDTO(fallbackTenantId);
    }

    @QueryCached(name = "TenantMembershipServiceImpl.listTenantMembers", keyPrefix = TENANT_MEMBER_LIST_KEY, seconds = HOURS_4, access = TeamQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user"})
    public TenantMembersListRespDTO listTenantMembers(Long userId, Long tenantId, Integer pageNum, Integer pageSize) {
        PaginationPolicy.validate(pageNum, pageSize);
        tenantAccess.requireTeamMember(userId, tenantId);

        Page<UserTenantDO> pageResult = userTenantService.pageActiveMembers(tenantId, pageNum, pageSize);

        List<Long> userIds = pageResult.getRecords().stream()
                .map(UserTenantDO::getUserId)
                .distinct()
                .toList();
        Map<Long, UserDirectoryPort.UserProfileView> userMap = userDirectory.findUsersByIds(userIds);

        List<TenantMembersListRespDTO.TenantMemberInfo> respList = pageResult.getRecords().stream()
                .map(ut -> {
                    TenantMembersListRespDTO.TenantMemberInfo memberInfo = new TenantMembersListRespDTO.TenantMemberInfo();
                    memberInfo.setUserId(ut.getUserId());
                    memberInfo.setRole(ut.getRole());
                    memberInfo.setJoinedAt(ut.getJoinedAt());
                    UserDirectoryPort.UserProfileView userDO = userMap.get(ut.getUserId());
                    if (userDO != null) {
                        memberInfo.setUsername(userDO.username());
                        memberInfo.setNickname(userDO.nickname());
                    }
                    return memberInfo;
                })
                .toList();

        return new TenantMembersListRespDTO(respList, pageResult.getTotal(), pageResult.getPages(), pageNum, pageSize);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean updateMemberRole(Long userId, Long tenantId, Long memberId, TenantMemberRoleUpdateReqDTO requestParam) {
        if (requestParam == null || !RoleEnum.isValidRole(requestParam.getNewRole())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_ROLE_ERROR);
        }
        TenantDO tenantDO = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenantDO == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        }
        Boolean userJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!Boolean.TRUE.equals(userJoinedTenant)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        if (!"TEAM".equals(tenantDO.getType())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE);
        }
        String operatorRole = userTenantService.getRoleByUserIdAndTenantId(userId, tenantId);
        RoleEnum operator = RoleEnum.valueOf(operatorRole);
        if (!operator.isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE);
        }
        Boolean memberJoinedTenant = userTenantService.isUserJoinedTenant(memberId, tenantId);
        if (!Boolean.TRUE.equals(memberJoinedTenant)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_NOT_JOINED);
        }
        String memberRole = userTenantService.getRoleByUserIdAndTenantId(memberId, tenantId);
        if (RoleEnum.valueOf(memberRole).isNotLowerThan(operator)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE);
        }
        String targetRole = requestParam.getNewRole();
        if (RoleEnum.valueOf(targetRole).isNotLowerThan(operator)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_UPDATE);
        }
        if (RoleEnum.ADMIN.name().equals(targetRole) && !RoleEnum.ADMIN.name().equals(memberRole)) {
            TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenantDO.getType(), tenantDO.getPlanTier());
            if (entitlement.maxAdmins() != null && userTenantService.countActiveAdmins(tenantId) >= entitlement.maxAdmins()) {
                throw new ClientException(TenantPlanErrorCodeEnum.PLAN_ADMIN_LIMIT_EXCEEDED);
            }
        }
        userTenantService.updateUserRole(memberId, tenantId, memberRole, targetRole);
        if (RoleEnum.valueOf(memberRole).isAdmin() && !RoleEnum.valueOf(targetRole).isAdmin()) {
            notifySubscriberAccessRevoked(tenantId, memberId, "SUBSCRIBER_DEMOTED");
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.MEMBER_ROLE_CHANGED).actor(userId)
                .target(TenantActivityTargetType.MEMBER, memberId, userDisplayName(memberId))
                .detail("oldRole", memberRole).detail("newRole", targetRole));

        String oldRoleName = ROLE_DISPLAY_MAP.getOrDefault(memberRole, memberRole);
        String newRoleName = ROLE_DISPLAY_MAP.getOrDefault(targetRole, targetRole);
        notificationService.publishNotification(
                tenantId, "SYSTEM", "INFO",
                "角色已变更",
                "您在租户「" + tenantDO.getName() + "」中的角色已被管理员从" + oldRoleName + "变更为" + newRoleName,
                null, List.of(memberId));

        return Boolean.TRUE;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean removeMember(Long userId, Long tenantId, Long memberId) {
        // 与 updateMemberRole 保持同一全局锁序（租户行排他锁在首位），防止与角色变更并发发生 TOCTOU 越权移除。
        TenantDO tenantDO = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenantDO == null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_EXIST);
        }
        Boolean userJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!Boolean.TRUE.equals(userJoinedTenant)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        if (!"TEAM".equals(tenantDO.getType())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE);
        }
        String operatorRole = userTenantService.getRoleByUserIdAndTenantId(userId, tenantId);
        RoleEnum operator = RoleEnum.valueOf(operatorRole);
        if (!operator.isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE);
        }
        Boolean memberJoinedTenant = userTenantService.isUserJoinedTenant(memberId, tenantId);
        if (!Boolean.TRUE.equals(memberJoinedTenant)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_NOT_JOINED);
        }
        String memberRole = userTenantService.getRoleByUserIdAndTenantId(memberId, tenantId);
        if (RoleEnum.valueOf(memberRole).isNotLowerThan(operator)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_MEMBER_CAN_NOT_REMOVE);
        }
        currentTenantStateService.removeMembershipAndFallback(memberId, tenantId);
        notifySubscriberAccessRevoked(tenantId, memberId, "SUBSCRIBER_REMOVED");
        record(tenantId, TenantActivityDraft.of(TenantActivityType.MEMBER_REMOVED).actor(userId)
                .target(TenantActivityTargetType.MEMBER, memberId, userDisplayName(memberId)));
        stringRedisTemplate.delete(RedisKeyConstant.USER_TENANT_RELATION_KEY + memberId + ":" + tenantId);

        notificationService.publishNotification(
                tenantId, "SYSTEM", "WARNING",
                "已被移出租户",
                "您已被管理员移出租户「" + tenantDO.getName() + "」",
                null, List.of(memberId));

        return Boolean.TRUE;
    }

    /**
     * 成员凭邀请码加入团队租户。
     *
     * <p>必须使用 {@code READ_COMMITTED}：方法开头需先读取邀请码以确定目标 {@code tenantId}，
     * 之后才加 {@code t_tenant} 排他锁；若使用 MySQL 默认 {@code REPEATABLE READ}，
     * 锁后的 {@code countActiveMembers} 普通快照读会命中锁前旧 ReadView，导致并发加入突破成员配额上限。</p>
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public TenantJoinRespDTO joinTenant(Long userId, TenantJoinReqDTO requestParam) {
        Long joinedTenantCount = userTenantService.getUserJoinedTenantCount(userId);
        if (joinedTenantCount >= 10) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_COUNT_EXCEEDS);
        }

        // 校验邀请码
        TenantInviteDO inviteDO = inviteService.validateAndGetInviteCode(requestParam.getInviteCode());
        Long tenantId = inviteDO.getTenantId();

        // 用户是否已经加入
        Boolean isJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (isJoinedTenant) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_HAS_BEEN_JOINED);
        }

        // 锁定目标租户行（全局锁序第一位），保证成员配额统计与加入动作原子串行
        TenantDO tenantDO = tenantMapper.selectActiveTenantForUpdate(tenantId);
        if (tenantDO == null || !"TEAM".equals(tenantDO.getType())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_JOIN_PROHIBITED);
        }
        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenantDO.getType(), tenantDO.getPlanTier());
        if (userTenantService.countActiveMembers(tenantId) >= entitlement.maxMembers()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_MEMBER_LIMIT_EXCEEDED);
        }

        // 有效加入审批模式：降级至免费版后存量 mode=1 在运行时自动回落为直接加入
        int effectiveApprovalMode = entitlement.joinApprovalEnabled() && Integer.valueOf(1).equals(tenantDO.getJoinApprovalMode())
                ? 1 : 0;

        // 直接加入模式
        if (effectiveApprovalMode == 0) {
            joinMember(userId, tenantId);
            record(tenantId, TenantActivityDraft.of(TenantActivityType.MEMBER_JOINED).actor(userId)
                    .target(TenantActivityTargetType.MEMBER, userId, userDisplayName(userId))
                    .detail("joinSource", "DIRECT_INVITE"));
            inviteService.incrementUsageCount(inviteDO.getId());
            return new TenantJoinRespDTO(false);
        }

        // 审批模式
        approvalService.createJoinRequest(userId, tenantId, inviteDO.getId(), tenantDO.getName());
        return new TenantJoinRespDTO(true);
    }

    @Transactional(rollbackFor = Exception.class)
    public void joinMember(Long userId, Long tenantId) {
        Boolean result = userTenantService.createUserTenant(userId, tenantId, RoleEnum.MEMBER.name());
        if (!result) {
            log.error("Join Tenant Error: tenant {}, user {}", tenantId, userId);
            throw new ServerException(TenantErrorCodeEnum.TENANT_JOIN_ERROR);
        }
    }

    private String userDisplayName(Long userId) {
        return userDirectory.findUser(userId)
                .map(UserDirectoryPort.UserProfileView::displayName)
                .orElseGet(() -> String.valueOf(userId));
    }

    private void record(Long tenantId, TenantActivityDraft draft) {
        activityRecorder.record(tenantId, draft);
    }

    private void notifySubscriberAccessRevoked(Long tenantId, Long userId, String reasonCode) {
        for (TenantSubscriptionLifecyclePort listener : subscriptionLifecycleListeners) {
            if (listener != null) {
                listener.onSubscriberAccessRevokedInTx(tenantId, userId, reasonCode);
            }
        }
    }
}
