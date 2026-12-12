package com.yonagi.verse.modules.identity.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant;
import com.yonagi.verse.modules.identity.api.UserClosedEvent;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.api.UserStatusEnum;
import com.yonagi.verse.modules.identity.infra.entity.ExternalIdentityDO;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.entity.UserExternalBindingDO;
import com.yonagi.verse.modules.identity.infra.mapper.ExternalIdentityMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserExternalBindingMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.web.dto.ConfirmCloseAccountReqDTO;
import com.yonagi.verse.modules.identity.web.dto.PrepareCloseAccountRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * 用户账号注销准备、发码与确认注销事务服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserAccountClosureService {

    private static final String CLOSE_ACCOUNT_WARNING_DESCRIPTION = "注销后将永久删除您的账号及相关数据，该操作不可恢复。";
    private static final List<String> CLOSE_ACCOUNT_WARNING_TIPS = List.of(
            "账号将无法登录 Verse",
            "您将退出所有租户",
            "个人租户及仅有您一人的团体租户将被删除",
            "您创建的 API Key 将全部失效",
            "您注册的 LLM Service 将停止提供服务",
            "历史 Token 统计数据将被清除"
    );

    private final UserMapper userMapper;
    private final List<AccountClosureSyncParticipant> accountClosureParticipants;
    private final VerificationSmsService verificationSms;
    private final AesUtil aesUtil;
    private final UserSecurityGuardMapper securityGuards;
    private final ExternalIdentityMapper externalIdentities;
    private final UserExternalBindingMapper externalBindings;
    private final EmailQuotaService emailQuota;
    private final StringRedisTemplate stringRedisTemplate;
    private final ReliableDomainEventPublisher reliableEvents;
    private final UserAccountSupport accountSupport;

    public PrepareCloseAccountRespDTO prepareCloseAccount(Long userId) {
        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        validateAccountClosureHandover(userId);
        PrepareCloseAccountRespDTO resp = new PrepareCloseAccountRespDTO();
        resp.setWarningDescription(CLOSE_ACCOUNT_WARNING_DESCRIPTION);
        resp.setWarningTips(CLOSE_ACCOUNT_WARNING_TIPS);
        return resp;
    }

    public Boolean closeAccountSendCode(Long userId) {
        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }
        validateAccountClosureHandover(userId);
        return verificationSms.sendAccountClosure(userId, aesUtil.decrypt(userDO.getPhone()));
    }

    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Boolean confirmCloseAccount(Long userId, ConfirmCloseAccountReqDTO requestParam) {
        // 与加入流程保持租户锁在用户锁之前，锁一直持有至注销和租户停用一起提交。
        List<AccountClosureSyncParticipant> participants = sortedClosureParticipants();
        List<Object> lockTokens = new ArrayList<>(participants.size());
        for (AccountClosureSyncParticipant participant : participants) {
            lockTokens.add(participant.lockBeforeUserLock(userId));
        }
        securityGuards.ensure(userId);
        securityGuards.lock(userId);
        // 注销与绑定共用身份锁序，删除当前关系并释放外部身份名额。
        List<UserExternalBindingDO> bindings = externalBindings.selectList(
                Wrappers.lambdaQuery(UserExternalBindingDO.class)
                        .eq(UserExternalBindingDO::getUserId, userId));
        bindings.stream()
                .map(UserExternalBindingDO::getExternalIdentityId)
                .distinct()
                .sorted()
                .forEach(externalIdentities::lock);
        UserDO userDO = accountSupport.queryActiveUserFromUserId(userId);
        if (userDO == null) {
            throw new ClientException(UserErrorCodeEnum.USER_NOT_EXIST);
        }

        emailQuota.lock(userDO.getEmailHash());
        securityGuards.lockUser(userId);

        // 锁范围变化时要求重试，不在用户锁后补拿租户锁；角色和人数仍实时复核。
        validateAccountClosureHandover(userId);
        for (int i = 0; i < participants.size(); i++) {
            participants.get(i).validateAfterUserLock(userId, lockTokens.get(i));
        }

        String codeKey = RedisKeyConstant.USER_CLOSE_ACCOUNT_SENDING_CODE_KEY + userId;
        String storedCode = stringRedisTemplate.opsForValue().get(codeKey);
        if (storedCode == null || !storedCode.equals(requestParam.getCode())) {
            throw new ClientException(UserErrorCodeEnum.USER_PHONE_CODE_ERROR);
        }
        stringRedisTemplate.delete(codeKey);

        // 注销账号并给 phone_hash / email_hash 添加后缀，释放原始值供新用户使用（数据库有唯一约束）
        String closedSuffix = ":" + userId;
        LambdaUpdateWrapper<UserDO> updateWrapper = Wrappers.lambdaUpdate(UserDO.class)
                .eq(UserDO::getUserId, userId)
                .set(UserDO::getStatus, UserStatusEnum.USER_STATUS_CLOSED.getStatusCode())
                .set(UserDO::getPhoneHash, userDO.getPhoneHash() + closedSuffix)
                .set(UserDO::getEmailHash, userDO.getEmailHash() + closedSuffix)
                .set(UserDO::getCancelTime, new Date())
                .set(UserDO::getDelFlag, 1);
        int update = userMapper.update(updateWrapper);
        if (update < 1) {
            log.error("Failed to close account for userId: {}", userId);
            throw new ServerException(UserErrorCodeEnum.USER_CLOSE_ACCOUNT_ERROR);
        }

        for (UserExternalBindingDO binding : bindings) {
            ExternalIdentityDO identity = externalIdentities.selectById(binding.getExternalIdentityId());
            identity.setBindingVersion(identity.getBindingVersion() + 1);
            externalIdentities.updateById(identity);
            externalBindings.deleteById(binding.getId());
            securityGuards.audit(UUID.randomUUID().toString().replace("-", ""), "CLOSE", binding.getProvider(),
                    userId, identity.getId(), binding.getId(), null, null, "UNBOUND");
        }
        securityGuards.invalidate(userId);

        // 提交前同步停用锁定租户并冻结个人公开资源，不能等待异步消息才生效。
        for (int i = 0; i < participants.size(); i++) {
            participants.get(i).onAccountClosedInTx(userId, lockTokens.get(i));
        }

        // 清理任务与注销状态原子提交；Broker 故障由现有 Outbox Relay 重试。
        reliableEvents.publish(UserClosedEvent.initial(userId), 0L);

        stringRedisTemplate.delete(RedisKeyConstant.USER_PROFILE_KEY + userId);
        stringRedisTemplate.delete(RedisKeyConstant.USER_PUBLIC_PROFILE_KEY + userId);
        String phoneHash = userDO.getPhoneHash();
        if (phoneHash != null) {
            stringRedisTemplate.opsForSet().remove(RedisKeyConstant.USER_PHONE_KEY + phoneHash, userId.toString());
        }
        String emailHash = userDO.getEmailHash();
        if (emailHash != null) {
            stringRedisTemplate.opsForSet().remove(
                    RedisKeyConstant.USER_EMAIL_COUNT_KEY + emailHash, userId.toString());
        }
        accountSupport.logoutAllDevices(userId);

        return Boolean.TRUE;
    }

    private void validateAccountClosureHandover(Long userId) {
        List<String> tenants = sortedClosureParticipants().stream()
                .flatMap(participant -> participant.listBlockingTeamNames(userId).stream())
                .toList();
        if (!tenants.isEmpty()) {
            throw new ClientException("您仍担任以下团体租户的超级管理员，请先完成租户交接后再注销："
                    + String.join("、", tenants), UserErrorCodeEnum.USER_TEAM_TENANT_HANDOVER_REQUIRED);
        }
    }

    private List<AccountClosureSyncParticipant> sortedClosureParticipants() {
        if (accountClosureParticipants == null || accountClosureParticipants.isEmpty()) {
            return List.of();
        }
        return accountClosureParticipants.stream()
                .sorted(Comparator.comparingInt(AccountClosureSyncParticipant::order))
                .toList();
    }
}
