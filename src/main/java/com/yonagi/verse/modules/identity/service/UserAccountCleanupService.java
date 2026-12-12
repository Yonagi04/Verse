package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.modules.identity.api.UserClosedEvent;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.common.async.outbox.DomainEventOutboxMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.api.UsageProjectionLockPort;
import com.yonagi.verse.modules.identity.api.UserAccountCleanupGate;
import com.yonagi.verse.modules.identity.api.UserClosedBatchCleaner;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/** 每次消费只完成一批统计删除；续跑任务与删除结果一起提交。 */
@Service
@RequiredArgsConstructor
public class UserAccountCleanupService {

    private final UserMapper users;
    private final UsageProjectionLockPort projectionLock;
    private final ReliableDomainEventPublisher events;
    private final DomainEventOutboxMapper outbox;
    private final List<UserClosedBatchCleaner> batchCleaners;
    private final List<UserAccountCleanupGate> completionGates;

    public static boolean isClosed(UserDO user) {
        return user != null && Integer.valueOf(2).equals(user.getStatus()) && Integer.valueOf(1).equals(user.getDelFlag());
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void cleanUsageBatch(UserClosedEvent event) {
        // 与投影重建固定按投影锁在先；随后用户锁与用量生产、消费串行化。
        projectionLock.requireProjectionLock();
        if (!isClosed(users.lockResourceOwner(event.getUserId()))) {
            throw new IllegalStateException("只能清理已注销账号的资源");
        }
        UserDO user = users.selectCleanupState(event.getUserId());
        LocalDateTime now = LocalDateTime.now();
        if (user.getResourceCleanupAt() == null) {
            boolean pending = false;
            if (batchCleaners != null) {
                for (UserClosedBatchCleaner cleaner : batchCleaners) {
                    if (cleaner.cleanBatch(event.getUserId())) {
                        pending = true;
                    }
                }
            }
            if (pending) {
                events.publish(UserClosedEvent.next(event.getUserId()), 0L);
            } else if (allGatesComplete(event.getUserId())
                    && users.completeResourceCleanup(event.getUserId(), now) != 1) {
                throw new IllegalStateException("注销清理完成状态更新失败");
            }
        }
        outbox.reconcileUserCleanup(event.getEventId(), now);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void enqueueHistorical(Long userId) {
        if (!isClosed(users.lockResourceOwner(userId))) {
            return;
        }
        UserDO user = users.selectCleanupState(userId);
        if (user.getResourceCleanupAt() == null && !anyGateWaitingForRetention(userId)
                && outbox.countEvent(UserClosedEvent.initialId(userId)) == 0) {
            events.publish(UserClosedEvent.initial(userId), 0L);
        }
    }

    private boolean allGatesComplete(Long userId) {
        if (completionGates == null) {
            return true;
        }
        for (UserAccountCleanupGate gate : completionGates) {
            if (!gate.isComplete(userId)) {
                return false;
            }
        }
        return true;
    }

    private boolean anyGateWaitingForRetention(Long userId) {
        if (completionGates == null) {
            return false;
        }
        for (UserAccountCleanupGate gate : completionGates) {
            if (gate.isWaitingForRetentionPolicy(userId)) {
                return true;
            }
        }
        return false;
    }
}
