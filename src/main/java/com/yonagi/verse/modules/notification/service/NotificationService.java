package com.yonagi.verse.modules.notification.service;

import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.cache.QueryCacheDependencies;
import com.yonagi.verse.common.cache.HourlyCacheBehavior;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;

import com.yonagi.verse.common.cache.QueryCached;
import com.yonagi.verse.common.cache.QueryCacheTtl;
import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.modules.notification.api.NotificationEvent;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.notification.domain.NotificationErrorCodeEnum;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.notification.infra.entity.NotificationDO;
import com.yonagi.verse.modules.notification.infra.entity.NotificationRecipientDO;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationMapper;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationRecipientMapper;
import com.yonagi.verse.modules.notification.web.dto.NotificationListReqDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationInfoRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationRecentListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationUnreadCountRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/01 21:38
 */
@Service
@RequiredArgsConstructor
@Slf4j
@QueryCacheDependencies({"t_notification"})
public class NotificationService {

    private final NotificationMapper notificationMapper;
    private final TenantAccessPort tenantAccess;
    private final NotificationRecipientMapper notificationRecipientMapper;
    private final DomainEventPublisher domainEventPublisher;
    private final QueryCache queryCache;
    private final NotificationCreationService notificationCreationService;

    @QueryCached(name = "NotificationServiceImpl.getNotificationList",
            keyPrefix = NOTIFICATION_LIST_KEY, seconds = MINUTES_10, access = NoQueryAccess.class,
            tables = {"t_notification", "t_notification_recipient"}, behavior = HourlyCacheBehavior.class)
    public NotificationListRespDTO getNotificationList(Long userId, NotificationListReqDTO requestParam) {
        PaginationPolicy.validate(requestParam.getPageNum(), requestParam.getPageSize());
        long startTime = System.currentTimeMillis() - Duration.ofDays(90).toMillis();
        // 筛选在数据库分页前执行，确保总条数与当前页使用相同条件。
        com.yonagi.verse.modules.notification.infra.projection.NotificationListQuery query = new com.yonagi.verse.modules.notification.infra.projection.NotificationListQuery(
                requestParam.getType(), requestParam.getSeverity(), requestParam.getIsRead());
        Page<com.yonagi.verse.modules.notification.infra.projection.NotificationListProjection> page = notificationRecipientMapper
                .selectPageByUserIdAndStartTime(new Page<>(requestParam.getPageNum(), requestParam.getPageSize()),
                        userId, startTime, query);
        List<NotificationListRespDTO.NotificationInfo> records = page.getRecords().stream()
                .map(row -> new NotificationListRespDTO.NotificationInfo()
                        .setNotificationId(row.getNotificationId())
                        .setTitle(row.getTitle())
                        .setContent(row.getContent())
                        .setType(row.getType())
                        .setSeverity(row.getSeverity())
                        .setIsRead(row.getIsRead())
                        .setCreateTime(row.getCreateTime()))
                .toList();
        return new NotificationListRespDTO()
                .setTotal((int) page.getTotal())
                .setRecords(records);
    }

    public NotificationInfoRespDTO getNotification(Long userId, Long notificationId) {
        // 查询通知接受表，如果查不到消息-个人关联就抛异常
        LambdaQueryWrapper<NotificationRecipientDO> queryWrapper = Wrappers.lambdaQuery(NotificationRecipientDO.class)
                .eq(NotificationRecipientDO::getUserId, userId)
                .eq(NotificationRecipientDO::getNotificationId, notificationId);
        NotificationRecipientDO notificationRecipientDO = notificationRecipientMapper.selectOne(queryWrapper);
        if (notificationRecipientDO == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }

        // 查询通知表
        // 只缓存正文，接收人校验和已读写入仍在每次请求执行。
        NotificationDO notificationDO = queryCache.read("notification-content", RedisKeyConstant.NOTIFICATION_INFO_KEY, notificationId, NotificationDO.class,
                List.of("t_notification"), java.util.concurrent.TimeUnit.SECONDS.toMillis(QueryCacheTtl.HOURS_24), () -> notificationMapper.selectOne(
                        Wrappers.lambdaQuery(NotificationDO.class).eq(NotificationDO::getNotificationId, notificationId)));
        if (notificationDO == null) throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        NotificationInfoRespDTO notificationInfoRespDTO = new NotificationInfoRespDTO();
        BeanUtil.copyProperties(notificationDO, notificationInfoRespDTO);
        notificationInfoRespDTO.setCreateTime(notificationRecipientDO.getCreateTime());

        // 更新通知接受表的已读状态
        LambdaUpdateWrapper<NotificationRecipientDO> updateWrapper = Wrappers.lambdaUpdate(NotificationRecipientDO.class)
                .eq(NotificationRecipientDO::getNotificationId, notificationId)
                .eq(NotificationRecipientDO::getUserId, userId)
                .set(NotificationRecipientDO::getIsRead, 1)
                .set(NotificationRecipientDO::getReadTime, new Date());
        int update = notificationRecipientMapper.update(updateWrapper);
        if (update < 0) {
            log.error("[notification] 标记通知为已读失败: userId={}, notificationId={}", userId, notificationId);
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED);
        }

        return notificationInfoRespDTO;
    }

    /**
     * 严格只读查询本人收到的单条通知详情（绝不执行已读状态写库，供 OpenAPI {@code GET} 使用）。
     *
     * @param userId         当前用户 ID
     * @param notificationId 通知业务 ID
     * @return 只读通知详情（含当前已读状态与已读时间）
     */
    public ReadOnlyNotificationDetail getNotificationReadOnly(Long userId, Long notificationId) {
        if (notificationId == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }
        LambdaQueryWrapper<NotificationRecipientDO> queryWrapper = Wrappers.lambdaQuery(NotificationRecipientDO.class)
                .eq(NotificationRecipientDO::getUserId, userId)
                .eq(NotificationRecipientDO::getNotificationId, notificationId);
        NotificationRecipientDO recipient = notificationRecipientMapper.selectOne(queryWrapper);
        if (recipient == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }

        NotificationDO notificationDO = queryCache.read(
                "notification-content",
                RedisKeyConstant.NOTIFICATION_INFO_KEY,
                notificationId,
                NotificationDO.class,
                List.of("t_notification"),
                java.util.concurrent.TimeUnit.SECONDS.toMillis(QueryCacheTtl.HOURS_24),
                () -> notificationMapper.selectOne(
                        Wrappers.lambdaQuery(NotificationDO.class).eq(NotificationDO::getNotificationId, notificationId)));
        if (notificationDO == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }
        return new ReadOnlyNotificationDetail(
                notificationDO.getNotificationId(),
                notificationDO.getType(),
                notificationDO.getSeverity(),
                notificationDO.getTitle(),
                notificationDO.getContent(),
                notificationDO.getSenderId(),
                Integer.valueOf(1).equals(recipient.getIsRead()),
                recipient.getReadTime(),
                recipient.getCreateTime());
    }

    /**
     * 显式将本人收到的指定通知标记为已读（幂等：已读时重复调用直接返回成功，跨用户或不存在返回 404）。
     *
     * @param userId         当前用户 ID
     * @param notificationId 通知业务 ID
     */
    public void markNotificationRead(Long userId, Long notificationId) {
        if (notificationId == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }
        NotificationRecipientDO recipient = notificationRecipientMapper.selectOne(
                Wrappers.lambdaQuery(NotificationRecipientDO.class)
                        .eq(NotificationRecipientDO::getUserId, userId)
                        .eq(NotificationRecipientDO::getNotificationId, notificationId));
        if (recipient == null) {
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND);
        }
        if (Integer.valueOf(1).equals(recipient.getIsRead())) {
            return;
        }
        int updated = notificationRecipientMapper.update(
                Wrappers.lambdaUpdate(NotificationRecipientDO.class)
                        .eq(NotificationRecipientDO::getNotificationId, notificationId)
                        .eq(NotificationRecipientDO::getUserId, userId)
                        .eq(NotificationRecipientDO::getIsRead, 0)
                        .set(NotificationRecipientDO::getIsRead, 1)
                        .set(NotificationRecipientDO::getReadTime, new Date()));
        if (updated < 0) {
            log.error("[notification] 标记单条通知已读失败: userId={}, notificationId={}", userId, notificationId);
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED);
        }
    }

    /** 严格只读的单条通知详情快照。 */
    public record ReadOnlyNotificationDetail(
            /** 通知业务 ID。 */ Long notificationId,
            /** 通知类型（SYSTEM / ANNOUNCEMENT）。 */ String type,
            /** 通知严重级别（INFO / WARNING / CRITICAL）。 */ String severity,
            /** 通知标题。 */ String title,
            /** 通知正文。 */ String content,
            /** 发送者用户 ID（系统通知为空）。 */ Long senderId,
            /** 当前是否已读。 */ boolean read,
            /** 已读时间（未读为空）。 */ Date readTime,
            /** 通知送达创建时间。 */ Date createTime) {
    }

    @QueryCached(name = "NotificationServiceImpl.getUnreadNotificationCount",
            keyPrefix = NOTIFICATION_UNREAD_COUNT_KEY, seconds = MINUTES_10, access = NoQueryAccess.class,
            tables = {"t_notification", "t_notification_recipient"}, behavior = HourlyCacheBehavior.class)
    public NotificationUnreadCountRespDTO getUnreadNotificationCount(Long userId) {
        long startTime = System.currentTimeMillis() - Duration.ofDays(90).toMillis();
        Long count = notificationRecipientMapper.selectCount(Wrappers.lambdaQuery(NotificationRecipientDO.class)
                .eq(NotificationRecipientDO::getUserId, userId)
                .eq(NotificationRecipientDO::getIsRead, 0)
                .ge(NotificationRecipientDO::getCreateTime, new Date(startTime)));

        return new NotificationUnreadCountRespDTO(count);
    }

    public Integer readAllUnreadNotifications(Long userId) {
        long startTime = System.currentTimeMillis() - Duration.ofDays(90).toMillis();
        LambdaUpdateWrapper<NotificationRecipientDO> updateWrapper = Wrappers.lambdaUpdate(NotificationRecipientDO.class)
                .eq(NotificationRecipientDO::getUserId, userId)
                .eq(NotificationRecipientDO::getIsRead, 0)
                .ge(NotificationRecipientDO::getCreateTime, new Date(startTime))
                .set(NotificationRecipientDO::getIsRead, 1)
                .set(NotificationRecipientDO::getReadTime, new Date());
        int updatedRows = notificationRecipientMapper.update(updateWrapper);
        if (updatedRows < 0) {
            log.error("[notification] 批量标记通知为已读失败: userId={}", userId);
            throw new ClientException(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED);
        }
        return updatedRows;
    }

    /**
     * 获取最近一天的通知列表
     * @param userId
     * @param tenantId
     * @return
     */
    @QueryCached(name = "NotificationServiceImpl.getRecentNotifications",
            keyPrefix = NOTIFICATION_RECENT_LIST_KEY, seconds = MINUTES_10, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_notification", "t_notification_recipient"}, behavior = HourlyCacheBehavior.class)
    public NotificationRecentListRespDTO getRecentNotifications(Long userId, Long tenantId) {
        validateTenantAndMembership(tenantId, userId);
        long startTime = System.currentTimeMillis() - Duration.ofDays(1).toMillis();
        List<com.yonagi.verse.modules.notification.infra.projection.NotificationRecentProjection> rows = notificationRecipientMapper
                .selectListByUserIdAndTenantIdAndStartTime(userId, tenantId, startTime);
        List<NotificationRecentListRespDTO.NotificationInfo> notificationInfos = rows == null
                ? new ArrayList<>()
                : rows.stream()
                        .map(row -> new NotificationRecentListRespDTO.NotificationInfo()
                                .setNotificationId(row.getNotificationId())
                                .setTitle(row.getTitle())
                                .setContent(row.getContent())
                                .setSeverity(row.getSeverity())
                                .setCreateTime(row.getCreateTime()))
                        .toList();
        NotificationRecentListRespDTO notificationRecentListRespDTO = new NotificationRecentListRespDTO(new ArrayList<>());
        notificationRecentListRespDTO.setRecords(notificationInfos);
        return notificationRecentListRespDTO;
    }

    private void validateTenantAndMembership(Long tenantId, Long userId) {
        tenantAccess.requireMember(userId, tenantId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void createAndPush(Long tenantId, String type, String severity,
                              String title, String content, Long senderId,
                              List<Long> recipientUserIds) {
        notificationCreationService.createAndPush(notificationEvent(tenantId, type, severity,
                title, content, senderId, recipientUserIds));
    }

    public void publishNotification(Long tenantId, String type, String severity,
                                    String title, String content, Long senderId,
                                    List<Long> recipientUserIds) {
        domainEventPublisher.publishInTx(notificationEvent(tenantId, type, severity,
                title, content, senderId, recipientUserIds));
    }

    private NotificationEvent notificationEvent(Long tenantId, String type, String severity,
                                                String title, String content, Long senderId,
                                                List<Long> recipientUserIds) {
        NotificationEvent event = new NotificationEvent();
        event.setNotificationId(SnowflakeIdUtil.nextId());
        event.setTenantId(tenantId);
        event.setType(type);
        event.setSeverity(severity);
        event.setTitle(title);
        event.setContent(content);
        event.setSenderId(senderId);
        event.setRecipientUserIds(List.copyOf(recipientUserIds));
        event.setKey(tenantId != null ? String.valueOf(tenantId) : event.getEventId());
        return event;
    }


}
