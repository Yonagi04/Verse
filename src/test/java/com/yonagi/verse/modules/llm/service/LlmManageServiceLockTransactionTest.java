package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelBudgetConfigPort;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link LlmManageService} 锁序不变量（锁外鉴权 -> 取锁 -> READ_COMMITTED 短事务 -> 提交/回滚 -> 安全解锁）、
 * 名称规范化与唯一键冲突精确映射。
 */
class LlmManageServiceLockTransactionTest {

    private final LlmServiceMapper llmServiceMapper = mock(LlmServiceMapper.class);
    private final TenantAccessPort tenantAccess = mock(TenantAccessPort.class);
    private final AesUtil aesUtil = mock(AesUtil.class);
    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final UserDirectoryPort userDirectory = mock(UserDirectoryPort.class);
    private final JwtUtil jwtUtil = mock(JwtUtil.class);
    private final RedissonClient redissonClient = mock(RedissonClient.class);
    private final LlmMetadataService metadataService = mock(LlmMetadataService.class);
    private final PricingConfigurationService pricingService = mock(PricingConfigurationService.class);
    private final TenantActivityPort activityRecorder = mock(TenantActivityPort.class);
    private final LlmServiceCapabilityMapper capabilityMapper = mock(LlmServiceCapabilityMapper.class);
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    private final ModelBudgetConfigPort costConfiguration = mock(ModelBudgetConfigPort.class);
    private final RLock lock = mock(RLock.class);

    private LlmManageService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "llm-lock-tx-test"),
                LlmServiceDO.class);
    }

    @BeforeEach
    void setUp() throws InterruptedException {
        service = new LlmManageService(
                llmServiceMapper,
                tenantAccess,
                aesUtil,
                redisTemplate,
                userDirectory,
                jwtUtil,
                redissonClient,
                metadataService,
                pricingService,
                activityRecorder,
                capabilityMapper,
                txManager);
        service.setCostConfiguration(costConfiguration);
        when(txManager.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
        when(redissonClient.getLock(any())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(userDirectory.lockActiveUserForShare(1L))
                .thenReturn(Optional.of(new UserDirectoryPort.UserProfileView(
                        1L, "admin", "管理员", null, 1, 0, 2L)));
        TenantAccessPort.TenantSnapshot snapshot = new TenantAccessPort.TenantSnapshot(2L, "team", "TEAM",
                com.yonagi.verse.modules.tenant.api.TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 0, 1, 0);
        when(tenantAccess.lockActiveTenantForUpdate(2L)).thenReturn(snapshot);
        when(tenantAccess.lockActiveTenantForShare(2L)).thenReturn(snapshot);
        when(aesUtil.encrypt("sk-plain")).thenReturn("encrypted-key");
    }

    @Test
    void enforcesSinglePublicConstructorAndNoOuterTransactionalOnLockedMethods() throws NoSuchMethodException {
        assertEquals(1, LlmManageService.class.getConstructors().length);
        Method addMethod = LlmManageService.class.getMethod(
                "addLlmService", Long.class, Long.class, LlmServiceAddReqDTO.class);
        Method updateMethod = LlmManageService.class.getMethod(
                "updateLlmService", Long.class, Long.class, Long.class, LlmServiceUpdateReqDTO.class);
        assertNull(addMethod.getAnnotation(Transactional.class));
        assertNull(updateMethod.getAnnotation(Transactional.class));
    }

    @Test
    void addExecutesAuthBeforeLockAndCommitsReadCommittedTxBeforeUnlock() throws InterruptedException {
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);

        LlmServiceAddReqDTO request = validAddRequest("  GPT-4o  ");
        assertTrue(service.addLlmService(1L, 2L, request));

        InOrder order = inOrder(tenantAccess, redissonClient, lock, txManager,
                costConfiguration, userDirectory, llmServiceMapper);
        order.verify(tenantAccess).requireMember(1L, 2L);
        order.verify(tenantAccess).requireAdmin(1L, 2L);
        order.verify(redissonClient).getLock(RedisKeyConstant.LLM_LOCK_KEY + "2:gpt-4o");
        order.verify(lock).tryLock(3L, 30L, TimeUnit.SECONDS);
        order.verify(txManager).getTransaction(argThat(
                def -> def.getIsolationLevel() == TransactionDefinition.ISOLATION_READ_COMMITTED));
        order.verify(costConfiguration).requireAdmin(2L, 1L);
        order.verify(userDirectory).lockActiveUserForShare(1L);
        order.verify(llmServiceMapper, org.mockito.Mockito.times(2)).selectCount(any());
        order.verify(llmServiceMapper).insert(any(LlmServiceDO.class));
        order.verify(txManager).commit(any());
        order.verify(lock).isHeldByCurrentThread();
        order.verify(lock).unlock();

        ArgumentCaptor<LlmServiceDO> captor = ArgumentCaptor.forClass(LlmServiceDO.class);
        verify(llmServiceMapper).insert(captor.capture());
        assertEquals("GPT-4o", captor.getValue().getName());
    }

    @Test
    void addRejectsUnauthorizedCallerBeforeTouchingRedisOrTransaction() {
        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireAdmin(4L, 2L);

        ClientException ex = assertThrows(ClientException.class,
                () -> service.addLlmService(4L, 2L, validAddRequest("gpt-4")));

        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), ex.getErrorCode());
        verifyNoInteractions(redissonClient, txManager, llmServiceMapper);
    }

    @Test
    void addDoesNotOpenTransactionWhenLockNotAcquiredOrInterrupted() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        ClientException busy = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(), busy.getErrorCode());
        verifyNoInteractions(txManager, llmServiceMapper);
        verify(lock, never()).unlock();

        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException("interrupted"));
        try {
            ServerException interrupted = assertThrows(ServerException.class,
                    () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
            assertEquals(LlmManageErrorCodeEnum.THREAD_INTERRUPTED.code(), interrupted.getErrorCode());
            assertTrue(Thread.currentThread().isInterrupted());
            verifyNoInteractions(txManager, llmServiceMapper);
            verify(lock, never()).unlock();
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void addRollsBackBeforeUnlockOnInLockDuplicateAndUniqueKeyVariants() throws InterruptedException {
        when(llmServiceMapper.selectCount(any())).thenReturn(1L);

        ClientException dup = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(), dup.getErrorCode());

        InOrder rollbackOrder = inOrder(lock, txManager);
        rollbackOrder.verify(lock).tryLock(3L, 30L, TimeUnit.SECONDS);
        rollbackOrder.verify(txManager).getTransaction(any());
        rollbackOrder.verify(txManager).rollback(any());
        rollbackOrder.verify(lock).unlock();

        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 't_llm_service.uk_tenant_name_del'"));
        ClientException nameKeyDup = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(), nameKeyDup.getErrorCode());

        when(llmServiceMapper.insert(any(LlmServiceDO.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 't_llm_service.uk_service_id'"));
        ServerException idKeyDup = assertThrows(ServerException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        assertEquals(LlmManageErrorCodeEnum.LLM_ADD_FAILED.code(), idKeyDup.getErrorCode());
    }

    @Test
    void addIgnoresExpiredLockOrUnlockFailureAfterCommitAndPreservesBusinessException() {
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        assertTrue(service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        verify(lock, never()).unlock();

        when(lock.isHeldByCurrentThread()).thenReturn(true);
        doThrow(new IllegalStateException("redis glitch")).when(lock).unlock();
        assertTrue(service.addLlmService(1L, 2L, validAddRequest("gpt-4")));

        when(llmServiceMapper.selectCount(any())).thenReturn(1L);
        ClientException preserved = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("gpt-4")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(), preserved.getErrorCode());
    }

    @Test
    void updateRenameAcquiresNormalizedLockOutsideTxAndCommitsBeforeUnlock() throws InterruptedException {
        when(llmServiceMapper.selectOne(any())).thenReturn(existingService("old-name"));
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(1);

        LlmServiceUpdateReqDTO request = new LlmServiceUpdateReqDTO();
        request.setName("  New-Model  ");

        assertTrue(service.updateLlmService(1L, 2L, 3L, request));

        InOrder order = inOrder(tenantAccess, redissonClient, lock, txManager, costConfiguration, llmServiceMapper);
        order.verify(tenantAccess).requireMember(1L, 2L);
        order.verify(tenantAccess).requireAdmin(1L, 2L);
        order.verify(redissonClient).getLock(RedisKeyConstant.LLM_LOCK_KEY + "2:new-model");
        order.verify(lock).tryLock(3L, 30L, TimeUnit.SECONDS);
        order.verify(txManager).getTransaction(argThat(
                def -> def.getIsolationLevel() == TransactionDefinition.ISOLATION_READ_COMMITTED));
        order.verify(costConfiguration).lockService(2L, 3L);
        order.verify(llmServiceMapper).selectCount(any());
        order.verify(llmServiceMapper).update(any(Wrapper.class));
        order.verify(txManager).commit(any());
        order.verify(lock).isHeldByCurrentThread();
        order.verify(lock).unlock();
    }

    @Test
    void updateWithoutNameSkipsRedisLockAndMapsRenameDuplicateKey() {
        when(llmServiceMapper.selectOne(any())).thenReturn(existingService("old-name"));
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(1);

        LlmServiceUpdateReqDTO nonRename = new LlmServiceUpdateReqDTO();
        nonRename.setDescription("仅修改描述");
        assertTrue(service.updateLlmService(1L, 2L, 3L, nonRename));
        verifyNoInteractions(redissonClient);

        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.update(any(Wrapper.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 'uk_tenant_name_del'"));
        LlmServiceUpdateReqDTO rename = new LlmServiceUpdateReqDTO();
        rename.setName("taken-name");

        ClientException ex = assertThrows(ClientException.class,
                () -> service.updateLlmService(1L, 2L, 3L, rename));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED.code(), ex.getErrorCode());
        verify(txManager).rollback(any());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void sanitizesLineBreaksInLockFailureLogs() throws InterruptedException {
        Logger logger = (Logger) LoggerFactory.getLogger(LlmManageService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                    .thenThrow(new InterruptedException("interrupted"));

            assertThrows(ServerException.class,
                    () -> service.addLlmService(1L, 2L, validAddRequest("gpt\r\nforged")));
            assertTrue(Thread.interrupted());

            LlmServiceUpdateReqDTO rename = new LlmServiceUpdateReqDTO();
            rename.setName("upd\nforged");
            assertThrows(ServerException.class,
                    () -> service.updateLlmService(1L, 2L, 3L, rename));
            assertTrue(Thread.interrupted());

            when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
            when(llmServiceMapper.selectCount(any())).thenReturn(0L);
            when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);
            doThrow(new IllegalStateException("redis glitch")).when(lock).unlock();
            assertTrue(service.addLlmService(1L, 2L, validAddRequest("key\r\nforged")));

            assertEquals(3, appender.list.size());
            assertTrue(appender.list.get(0).getFormattedMessage().contains("name=gpt__forged"));
            assertTrue(appender.list.get(1).getFormattedMessage().contains("name=upd_forged"));
            assertTrue(appender.list.get(2).getFormattedMessage().contains("key__forged"));
            for (ILoggingEvent event : appender.list) {
                assertFalse(event.getFormattedMessage().contains("\r"));
                assertFalse(event.getFormattedMessage().contains("\n"));
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void downgradedTenantUpdateAllowsPreservedPeakPricingAndRejectsModifiedPeakPricing() {
        when(llmServiceMapper.selectOne(any())).thenReturn(existingService("GPT-4o"));
        when(llmServiceMapper.update(any())).thenReturn(1);
        when(capabilityMapper.selectList(any())).thenReturn(java.util.List.of());

        PricingConfigReqDTO pricing = new PricingConfigReqDTO();
        pricing.setEnabled(true);
        pricing.setBillingMode("TOKEN");
        PricingConfigReqDTO.PeakPeriodReqDTO peak = new PricingConfigReqDTO.PeakPeriodReqDTO();
        peak.setWeekdays(java.util.List.of(1, 5));
        peak.setStartTime("09:00");
        peak.setEndTime("18:00");
        pricing.setPeakPeriods(java.util.List.of(peak));

        LlmServiceUpdateReqDTO update = new LlmServiceUpdateReqDTO();
        update.setDescription("仅更新描述");
        update.setPricing(pricing);

        // 标准版（peakPricingEnabled=false）携带未改动存量分时段定价 -> 差量放行
        when(pricingService.preservesExistingPeakPeriods(2L, 3L, pricing)).thenReturn(true);
        assertTrue(service.updateLlmService(1L, 2L, 3L, update));

        // 改动/新增分时段定价 -> 拒绝并抛 PLAN_FEATURE_NOT_AVAILABLE
        when(pricingService.preservesExistingPeakPeriods(2L, 3L, pricing)).thenReturn(false);
        ClientException ex = assertThrows(ClientException.class,
                () -> service.updateLlmService(1L, 2L, 3L, update));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), ex.getErrorCode());
    }

    @Test
    void addAndUpdateEnforceModelCountLimitRateLimitAndFallbackPlanGates() {
        TenantAccessPort.TenantSnapshot freeSnap = new TenantAccessPort.TenantSnapshot(
                2L, "team", "TEAM", com.yonagi.verse.modules.tenant.api.TenantPlanTier.FREE,
                0L, 1L, 1, null, null, 0, 0, 0);
        when(tenantAccess.lockActiveTenantForUpdate(2L)).thenReturn(freeSnap);

        // 1. 新增模型达到免费版上限（5）拒绝
        when(llmServiceMapper.selectCount(any())).thenReturn(5L);
        ClientException countEx = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("m-cap")));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_LLM_SERVICE_LIMIT_EXCEEDED.code(), countEx.getErrorCode());

        // 2. 免费版新增模型开启模型级限流被拒绝；新增分时段定价被拒绝
        when(llmServiceMapper.selectCount(any())).thenReturn(1L);
        LlmServiceAddReqDTO withRpm = validAddRequest("m-rpm");
        withRpm.setRpm(10);
        ClientException freeRpm = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, withRpm));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), freeRpm.getErrorCode());

        LlmServiceAddReqDTO withPeak = validAddRequest("m-peak");
        PricingConfigReqDTO peakCfg = new PricingConfigReqDTO();
        peakCfg.setEnabled(true);
        peakCfg.setBillingMode("TOKEN");
        PricingConfigReqDTO.PeakPeriodReqDTO period = new PricingConfigReqDTO.PeakPeriodReqDTO();
        period.setWeekdays(java.util.List.of(1));
        period.setStartTime("09:00");
        period.setEndTime("18:00");
        peakCfg.setPeakPeriods(java.util.List.of(period));
        withPeak.setPricing(peakCfg);
        ClientException freePeak = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, withPeak));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), freePeak.getErrorCode());

        // 3. 标准版模型级 RPM/TPM 超过上限拒绝
        TenantAccessPort.TenantSnapshot stdSnap = new TenantAccessPort.TenantSnapshot(
                2L, "team", "TEAM", com.yonagi.verse.modules.tenant.api.TenantPlanTier.STANDARD,
                0L, 1L, 1, null, null, 0, 0, 0);
        when(tenantAccess.lockActiveTenantForUpdate(2L)).thenReturn(stdSnap);
        LlmServiceAddReqDTO overRpm = validAddRequest("m-over-rpm");
        overRpm.setRpm(1000);
        ClientException overRpmEx = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, overRpm));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(), overRpmEx.getErrorCode());

        LlmServiceAddReqDTO overTpm = validAddRequest("m-over-tpm");
        overTpm.setTpm(2_000_000);
        ClientException overTpmEx = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, overTpm));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP.code(), overTpmEx.getErrorCode());

        // 4. 免费版编辑模型尝试新增 Fallback 被拒绝
        when(tenantAccess.lockActiveTenantForUpdate(2L)).thenReturn(freeSnap);
        when(tenantAccess.lockActiveTenantForShare(2L)).thenReturn(freeSnap);
        when(llmServiceMapper.selectOne(any())).thenReturn(existingService("GPT-4o"));
        when(capabilityMapper.selectList(any())).thenReturn(java.util.List.of());
        LlmServiceUpdateReqDTO addFallback = new LlmServiceUpdateReqDTO();
        addFallback.setFallbackServiceId(99L);
        ClientException fbEx = assertThrows(ClientException.class,
                () -> service.updateLlmService(1L, 2L, 3L, addFallback));
        assertEquals(TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE.code(), fbEx.getErrorCode());
    }

    @Test
    void addAndUpdateRejectReservedAutoRoutingAliasesBeforeLocking() {
        ClientException addAuto = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("auto")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_RESERVED.code(), addAuto.getErrorCode());

        ClientException addPrefixed = assertThrows(ClientException.class,
                () -> service.addLlmService(1L, 2L, validAddRequest("AUTO:cost")));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_RESERVED.code(), addPrefixed.getErrorCode());

        LlmServiceUpdateReqDTO renameToAuto = new LlmServiceUpdateReqDTO();
        renameToAuto.setName(" auto:quality ");
        ClientException updateAuto = assertThrows(ClientException.class,
                () -> service.updateLlmService(1L, 2L, 3L, renameToAuto));
        assertEquals(LlmManageErrorCodeEnum.LLM_NAME_RESERVED.code(), updateAuto.getErrorCode());

        verifyNoInteractions(redissonClient);
    }

    private LlmServiceAddReqDTO validAddRequest(String name) {
        LlmServiceAddReqDTO request = new LlmServiceAddReqDTO();
        request.setName(name);
        request.setProvider("openai");
        request.setApiUrl("https://example.invalid/v1");
        request.setApiKey("sk-plain");
        request.setModelName("gpt-4o");
        return request;
    }

    private LlmServiceDO existingService(String name) {
        return LlmServiceDO.builder()
                .serviceId(3L)
                .tenantId(2L)
                .name(name)
                .provider("openai")
                .apiUrl("https://example.invalid/v1")
                .apiKey("encrypted-key")
                .credentialMode("API_KEY")
                .status(1)
                .build();
    }
}
