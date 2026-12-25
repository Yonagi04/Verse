package com.yonagi.verse.modules.tenant.service;

import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.infra.entity.TenantDO;
import com.yonagi.verse.modules.tenant.infra.entity.TenantJoinRequestDO;
import com.yonagi.verse.modules.tenant.infra.entity.UserTenantDO;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantInviteMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantJoinRequestMapper;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.tenant.api.TeamAdminQueryAccess;

import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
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
import com.yonagi.verse.modules.tenant.domain.TenantJoinRequestStatusEnum;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinRejectReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantJoinReqListRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantNotificationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class TenantApprovalService {

    private final TenantAccessPolicy tenantAccess;
    private final TenantJoinRequestMapper tenantJoinRequestMapper;
    private final TenantValidationHelper validationHelper;
    private final UserTenantService userTenantService;
    private final StringRedisTemplate stringRedisTemplate;
    private final TenantNotificationPort notificationService;
    private final TenantInviteService inviteService;
    private final UserDirectoryPort userDirectory;
    private final TenantInviteMapper tenantInviteMapper;
    private final TenantActivityRecorder activityRecorder;

    @QueryCached(name = "TenantApprovalServiceImpl.listJoinRequests", keyPrefix = TENANT_JOIN_REQUEST_LIST_KEY, seconds = MINUTES_30, access = TeamAdminQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_tenant_join_request"})
    public TenantJoinReqListRespDTO listJoinRequests(Long userId, Long tenantId, Integer pageNum, Integer pageSize) {
        if (pageSize == null) {
            pageSize = 10;
        }
        PaginationPolicy.validate(pageNum, pageSize);
        tenantAccess.requireTeamAdmin(userId, tenantId);
        Page<com.yonagi.verse.modules.tenant.infra.projection.TenantJoinRequestListProjection> pages = tenantJoinRequestMapper.selectPageByTenantId(new Page<>(pageNum, pageSize), tenantId);
        List<TenantJoinReqListRespDTO.TenantJoinReqInfo> records = pages.getRecords().stream()
                .map(row -> new TenantJoinReqListRespDTO.TenantJoinReqInfo()
                        .setRequestId(row.getRequestId())
                        .setUserId(row.getUserId())
                        .setUsername(row.getUsername())
                        .setInviteCode(row.getInviteCode())
                        .setStatus(row.getStatus())
                        .setReviewedBy(row.getReviewedBy())
                        .setReviewComment(row.getReviewComment())
                        .setRequestedAt(row.getRequestedAt())
                        .setReviewedAt(row.getReviewedAt()))
                .toList();
        TenantJoinReqListRespDTO resp = new TenantJoinReqListRespDTO();
        resp.setRequestList(records);
        resp.setTotal(pages.getTotal());
        resp.setTotalPages(pages.getPages());
        resp.setPage(pageNum);
        resp.setPageSize(pageSize);
        return resp;
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean approveJoinRequest(Long userId, Long tenantId, Long requestId) {
        TenantDO tenantDO = tenantAccess.lockActiveTenantForUpdateEntity(tenantId);
        Boolean isJoinedTenant = userTenantService.isUserJoinedTenant(userId, tenantId);
        if (!Boolean.TRUE.equals(isJoinedTenant)) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED);
        }
        if (!"TEAM".equals(tenantDO.getType())) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        String operatorRole = userTenantService.getRoleByUserIdAndTenantId(userId, tenantId);
        if (operatorRole == null || !RoleEnum.valueOf(operatorRole).isAdmin()) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
        TenantPlanEntitlement entitlement = TenantPlanPolicy.resolve(tenantDO.getType(), tenantDO.getPlanTier());
        if (userTenantService.countActiveMembers(tenantId) >= entitlement.maxMembers()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_MEMBER_LIMIT_EXCEEDED);
        }
        TenantJoinRequestDO requestDO = validateJoinRequest(userId, tenantId, requestId);
        LambdaUpdateWrapper<TenantJoinRequestDO> updateWrapper = Wrappers.lambdaUpdate(TenantJoinRequestDO.class)
                .eq(TenantJoinRequestDO::getRequestId, requestId)
                .eq(TenantJoinRequestDO::getTenantId, tenantId)
                .eq(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.PENDING.name())
                .set(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.APPROVED.name())
                .set(TenantJoinRequestDO::getReviewedAt, new Date())
                .set(TenantJoinRequestDO::getReviewedBy, userId);
        int update = tenantJoinRequestMapper.update(updateWrapper);
        if (update < 1) {
            log.error("Approve Join Request Error: tenant {}, requestId {}", tenantId, requestId);
            throw new ServerException(TenantErrorCodeEnum.REQUEST_STATUS_UPDATE_ERROR);
        }
        // 将申请人加入租户
        realJoinTenant(requestDO.getUserId(), tenantId);
        record(tenantId, TenantActivityDraft.of(TenantActivityType.MEMBER_JOINED).actor(userId)
                .target(TenantActivityTargetType.MEMBER, requestDO.getUserId(), userDisplayName(requestDO.getUserId()))
                .detail("joinSource", "APPROVAL"));
        // 邀请码使用次数+1
        inviteService.incrementUsageCount(requestDO.getInviteId());
        // 通知申请人（事务提交后异步投递）
        notificationService.publishNotification(tenantId, "SYSTEM", "INFO",
                "加入租户申请已批准",
                "您加入租户「" + tenantDO.getName() + "」的申请已被管理员批准",
                null, java.util.List.of(requestDO.getUserId()));
        // 删除缓存
        stringRedisTemplate.delete(RedisKeyConstant.TENANT_JOIN_REQUEST_KEY + requestId);
        return Boolean.TRUE;
    }

    @Transactional(rollbackFor = Exception.class)
    public Boolean rejectJoinRequest(Long userId, Long tenantId, Long requestId, TenantJoinRejectReqDTO requestParam) {
        TenantDO tenantDO = tenantAccess.requireTeamAdminEntity(userId, tenantId, TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        TenantJoinRequestDO tenantJoinRequestDO = validateJoinRequest(userId, tenantId, requestId);
        String reviewComment = requestParam == null ? null : requestParam.getReviewComment();
        int update = tenantJoinRequestMapper.update(Wrappers.lambdaUpdate(TenantJoinRequestDO.class)
                .eq(TenantJoinRequestDO::getRequestId, requestId)
                .eq(TenantJoinRequestDO::getTenantId, tenantId)
                .eq(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.PENDING.name())
                .set(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.REJECTED.name())
                .set(TenantJoinRequestDO::getReviewedAt, new Date())
                .set(TenantJoinRequestDO::getReviewedBy, userId)
                .set(TenantJoinRequestDO::getReviewComment, reviewComment));
        if (update < 1) {
            log.error("Reject Join Request Error: tenant {}, requestId {}", tenantId, requestId);
            throw new ServerException(TenantErrorCodeEnum.REQUEST_STATUS_UPDATE_ERROR);
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.JOIN_REQUEST_REJECTED).actor(userId)
                .target(TenantActivityTargetType.MEMBER, tenantJoinRequestDO.getUserId(), userDisplayName(tenantJoinRequestDO.getUserId())));
        notificationService.publishNotification(tenantId, "SYSTEM", "INFO",
                "申请被拒绝",
                reviewComment == null ? "您加入" + tenantDO.getName() + "的申请已被管理员拒绝" : "您加入" + tenantDO.getName() + "的申请已被管理员拒绝，理由：" + reviewComment,
                null, java.util.List.of(tenantJoinRequestDO.getUserId()));
        stringRedisTemplate.delete(RedisKeyConstant.TENANT_JOIN_REQUEST_KEY + requestId);
        return Boolean.TRUE;
    }

    @QueryCached(name = "TenantApprovalServiceImpl.getUnreviewedJoinReqCount", keyPrefix = TENANT_JOIN_REQUEST_UNREVIEWED_COUNT_KEY, seconds = MINUTES_30, access = TeamAdminQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_tenant_join_request"})
    public Long getUnreviewedJoinReqCount(Long userId, Long tenantId) {
        tenantAccess.requireTeamAdmin(userId, tenantId);
        return tenantJoinRequestMapper.selectCount(Wrappers.lambdaQuery(TenantJoinRequestDO.class)
                .eq(TenantJoinRequestDO::getTenantId, tenantId)
                .eq(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.PENDING.name()));
    }

    @Transactional(rollbackFor = Exception.class)
    public void createJoinRequest(Long userId, Long tenantId, Long inviteId, String tenantName) {
        TenantJoinRequestDO tenantJoinRequestDO = tenantJoinRequestMapper.selectOne(Wrappers.lambdaQuery(TenantJoinRequestDO.class)
                .eq(TenantJoinRequestDO::getUserId, userId)
                .eq(TenantJoinRequestDO::getTenantId, tenantId)
                .eq(TenantJoinRequestDO::getStatus, TenantJoinRequestStatusEnum.PENDING.name()));
        if (tenantJoinRequestDO != null) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_JOIN_REQUEST_PENDING_EXISTS);
        }
        TenantJoinRequestDO newRequest = new TenantJoinRequestDO();
        newRequest.setRequestId(SnowflakeIdUtil.nextId());
        newRequest.setTenantId(tenantId);
        newRequest.setUserId(userId);
        newRequest.setInviteId(inviteId);
        newRequest.setStatus(TenantJoinRequestStatusEnum.PENDING.name());
        newRequest.setRequestedAt(new Date());
        int inserted = tenantJoinRequestMapper.insert(newRequest);
        if (inserted < 1) {
            log.error("Create tenant join request error: tenant {}, user {}", tenantId, userId);
            throw new ServerException(TenantErrorCodeEnum.TENANT_JOIN_REQUEST_CREATE_ERROR);
        }

        // 通知所有管理员
        List<Long> adminIdList = userTenantService.getTenantAdmins(tenantId)
                .stream().map(UserTenantDO::getUserId).toList();
        String applicantName = userDirectory.findNotDeletedUser(userId)
                .map(UserDirectoryPort.UserProfileView::username)
                .orElseGet(() -> String.valueOf(userId));
        notificationService.publishNotification(tenantId, "SYSTEM", "INFO",
                "租户加入申请", "用户" + applicantName + "申请加入租户" + tenantName,
                null, adminIdList);
    }

    private TenantJoinRequestDO validateJoinRequest(Long userId, Long tenantId, Long requestId) {
        // 审批状态属于写操作前置条件，实时读取数据库，不能接受缓存中的旧状态。
        // 按租户限定资源，跨租户与不存在使用同一错误，避免泄露其他租户的申请信息。
        TenantJoinRequestDO requestDO = tenantJoinRequestMapper.selectOne(Wrappers.lambdaQuery(TenantJoinRequestDO.class)
                .eq(TenantJoinRequestDO::getRequestId, requestId)
                .eq(TenantJoinRequestDO::getTenantId, tenantId));
        if (requestDO == null) {
            throw new ClientException(TenantErrorCodeEnum.REQUEST_NOT_FOUND);
        }
        if (requestDO.getUserId().equals(userId)) {
            throw new ClientException(TenantErrorCodeEnum.REQUEST_APPROVE_SELF_ERROR);
        }
        if (!TenantJoinRequestStatusEnum.PENDING.name().equals(requestDO.getStatus())) {
            throw new ClientException(TenantErrorCodeEnum.REQUEST_HAS_BEEN_REVIEWED);
        }
        return requestDO;
    }

    /**
     * 将用户加入租户。
     * 临时方法，在 TenantMembershipService 创建后将改为调用 membershipService.joinMember()。
     */
    private void realJoinTenant(Long userId, Long tenantId) {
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
}
