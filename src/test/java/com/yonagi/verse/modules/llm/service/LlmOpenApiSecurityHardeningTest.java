package com.yonagi.verse.modules.llm.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.api.PricingConfigRespDTO;
import com.yonagi.verse.modules.llm.domain.LlmAuditErrorCodeEnum;
import com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceInfoRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceRemoveReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantMembershipSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 IMP-04 安全与并发加固：
 * 1. {@link LlmManageService} 在 {@code costConfiguration == null} 时仍无条件执行管理员校验与锁保护；
 * 2. {@code addLlmServiceForOpenApi} / {@code updateLlmServiceForOpenApi} 同事务返回含非空时间与脱敏密钥的详情快照；
 * 3. {@code disableLlmService} / {@code enableLlmService} 全局锁序、并发条件更新与 {@code prepareRemove/remove} 管理员校验；
 * 4. {@link LlmAuditAccessPolicy} / {@link LlmAuditService} 无状态 OpenAPI 实时角色解析与 {@code contributeParameters} 缓存键隔离。
 */
class LlmOpenApiSecurityHardeningTest {

    private LlmServiceMapper llmServiceMapper;
    private TenantAccessPort tenantAccess;
    private AesUtil aesUtil;
    private StringRedisTemplate redisTemplate;
    private UserDirectoryPort userDirectory;
    private JwtUtil jwtUtil;
    private RedissonClient redissonClient;
    private LlmMetadataService metadataService;
    private PricingConfigurationService pricingService;
    private TenantActivityPort activityRecorder;
    private LlmServiceCapabilityMapper capabilityMapper;
    private PlatformTransactionManager txManager;
    private RLock lock;
    private LlmManageService manageService;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "llm-openapi-hardening-test"),
                LlmServiceDO.class);
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "llm-audit-hardening-test"),
                LlmAuditLogDO.class);
    }

    @BeforeEach
    void setUp() throws InterruptedException {
        llmServiceMapper = mock(LlmServiceMapper.class);
        tenantAccess = mock(TenantAccessPort.class);
        aesUtil = mock(AesUtil.class);
        redisTemplate = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        userDirectory = mock(UserDirectoryPort.class);
        jwtUtil = mock(JwtUtil.class);
        redissonClient = mock(RedissonClient.class);
        metadataService = mock(LlmMetadataService.class);
        pricingService = mock(PricingConfigurationService.class);
        activityRecorder = mock(TenantActivityPort.class);
        capabilityMapper = mock(LlmServiceCapabilityMapper.class);
        txManager = mock(PlatformTransactionManager.class);
        lock = mock(RLock.class);

        // 故意不注入 costConfiguration，验证无预算模块时仍无条件强制管理员鉴权与服务行锁
        manageService = new LlmManageService(
                llmServiceMapper, tenantAccess, aesUtil, redisTemplate, userDirectory, jwtUtil,
                redissonClient, metadataService, pricingService, activityRecorder, capabilityMapper, txManager);

        when(txManager.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
        when(redissonClient.getLock(any())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        TenantSnapshot standardTenant = new TenantSnapshot(2L, "team", "TEAM",
                TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 0, 1, 1);
        when(tenantAccess.lockActiveTenantForUpdate(2L)).thenReturn(standardTenant);
        when(tenantAccess.lockActiveTenantForShare(2L)).thenReturn(standardTenant);
        when(tenantAccess.requireMembership(1L, 2L)).thenReturn(new TenantMembershipSnapshot(1L, 2L, "ADMIN"));
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(1L, "alice", "Alice", null, 1, 0, 2L)));
        when(userDirectory.findActiveUser(1L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(1L, "alice", "Alice", null, 1, 0, 2L)));
        when(aesUtil.encrypt("sk-upstream-secret-9999")).thenReturn("enc-secret");
        when(aesUtil.decrypt("enc-existing")).thenReturn("sk-existing-secret-8888");
    }

    @Test
    void addUpdateAndRemoveUnconditionallyRejectMemberEvenWithoutCostConfiguration() {
        doThrow(new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED))
                .when(tenantAccess).requireAdmin(20L, 2L);

        ClientException addEx = assertThrows(ClientException.class,
                () -> manageService.addLlmServiceForOpenApi(20L, 2L, sampleAddRequest()));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), addEx.getErrorCode());

        LlmServiceUpdateReqDTO patch = new LlmServiceUpdateReqDTO();
        patch.setDescription("hack");
        ClientException updateEx = assertThrows(ClientException.class,
                () -> manageService.updateLlmServiceForOpenApi(20L, 2L, 3L, patch));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), updateEx.getErrorCode());

        ClientException prepEx = assertThrows(ClientException.class,
                () -> manageService.prepareRemoveLlmService(20L, 2L, 3L));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), prepEx.getErrorCode());

        LlmServiceRemoveReqDTO removeReq = new LlmServiceRemoveReqDTO();
        removeReq.setToken("tok");
        ClientException remEx = assertThrows(ClientException.class,
                () -> manageService.removeLlmService(20L, 2L, 3L, removeReq));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), remEx.getErrorCode());

        verifyNoInteractions(redissonClient, llmServiceMapper);
    }

    @Test
    void addForOpenApiAssemblesDetailSnapshotInSameTransactionWithNonNullCreateTimeAndMaskedKey() {
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);
        when(metadataService.tags(anyLong())).thenReturn(List.of("chat"));

        LlmServiceAddReqDTO req = sampleAddRequest();
        req.setTagCodes(List.of("chat"));
        LlmServiceInfoRespDTO detail = manageService.addLlmServiceForOpenApi(1L, 2L, req);

        assertNotNull(detail);
        assertNotNull(detail.getServiceId());
        assertNotNull(detail.getCreateTime());
        assertEquals("gpt-4o-open", detail.getName());
        assertEquals("alice", detail.getCreatedByUsername());
        assertNotNull(detail.getApiKey());
        assertFalse(detail.getApiKey().contains("sk-upstream-secret-9999"));
        assertEquals(List.of("chat"), detail.getTagCodes());
        // 省略 pricing 时与 GET/PATCH 契约一致，直接返回 enabled=false 且不额外查库
        assertNotNull(detail.getPricing());
        assertEquals(Boolean.FALSE, detail.getPricing().getEnabled());
        assertNotNull(detail.getCapabilities());
        assertEquals(1, detail.getCapabilities().size());
        assertEquals(Boolean.TRUE, detail.getCapabilities().getFirst().getEnabled());
        verify(pricingService, never()).current(anyLong());
        // 不触发提交后二次 selectOne
        verify(llmServiceMapper, never()).selectOne(any());
        verify(txManager).commit(any());
    }

    @Test
    void addForOpenApiNormalizesCapabilitiesEnabledAndMatchesPricingContractWithGetAndPatch() {
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);

        // 1. 显式传入 capabilities 但省略 enabled（null）与显式 false，同时传入 pricing.enabled=false
        CapabilityBindingReqDTO chat = new CapabilityBindingReqDTO();
        chat.setOperation("CHAT_COMPLETIONS");
        chat.setUpstreamProtocol("OPENAI_COMPAT");
        chat.setEnabled(null);
        CapabilityBindingReqDTO embeddings = new CapabilityBindingReqDTO();
        embeddings.setOperation("EMBEDDINGS");
        embeddings.setUpstreamProtocol("OPENAI_COMPAT");
        embeddings.setEnabled(false);

        PricingConfigReqDTO disabledPricingReq = new PricingConfigReqDTO();
        disabledPricingReq.setEnabled(false);

        LlmServiceAddReqDTO req = sampleAddRequest();
        req.setCapabilities(List.of(chat, embeddings));
        req.setPricing(disabledPricingReq);

        LlmServiceInfoRespDTO detail = manageService.addLlmServiceForOpenApi(1L, 2L, req);

        assertNotNull(detail.getPricing());
        assertEquals(Boolean.FALSE, detail.getPricing().getEnabled());
        verify(pricingService).replace(anyLong(), any(LlmServiceDO.class), any(PricingConfigReqDTO.class));
        verify(pricingService, never()).current(anyLong());

        assertEquals(2, detail.getCapabilities().size());
        assertNotSame(chat, detail.getCapabilities().get(0));
        assertEquals("CHAT_COMPLETIONS", detail.getCapabilities().get(0).getOperation());
        assertEquals(Boolean.TRUE, detail.getCapabilities().get(0).getEnabled());
        assertEquals("EMBEDDINGS", detail.getCapabilities().get(1).getOperation());
        assertEquals(Boolean.FALSE, detail.getCapabilities().get(1).getEnabled());
        // 入参 DTO 不得被原地修改
        assertNull(chat.getEnabled());

        // 2. 启用 pricing 时复用 pricingService.current() 快照
        PricingConfigReqDTO enabledPricingReq = new PricingConfigReqDTO();
        enabledPricingReq.setEnabled(true);
        PricingConfigRespDTO activePricing = new PricingConfigRespDTO();
        activePricing.setEnabled(true);
        activePricing.setBillingMode("REQUEST");
        activePricing.setCurrency("CNY");
        when(pricingService.current(anyLong())).thenReturn(activePricing);

        LlmServiceAddReqDTO pricedReq = sampleAddRequest();
        pricedReq.setPricing(enabledPricingReq);
        LlmServiceInfoRespDTO pricedDetail = manageService.addLlmServiceForOpenApi(1L, 2L, pricedReq);

        assertNotNull(pricedDetail.getPricing());
        assertEquals(Boolean.TRUE, pricedDetail.getPricing().getEnabled());
        assertEquals("REQUEST", pricedDetail.getPricing().getBillingMode());
        verify(pricingService).current(anyLong());
    }

    @Test
    void updateForOpenApiLocksServiceRowAndAssemblesUpdatedDetailInSameTransaction() {
        LlmServiceDO before = existingService(1, "enc-existing");
        LlmServiceDO after = existingService(1, "enc-existing");
        after.setDescription("更新后描述");
        when(llmServiceMapper.lockByServiceId(2L, 3L)).thenReturn(3L);
        when(llmServiceMapper.selectOne(any())).thenReturn(before, after);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(1);
        when(capabilityMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tags(3L)).thenReturn(List.of());

        LlmServiceUpdateReqDTO req = new LlmServiceUpdateReqDTO();
        req.setDescription("更新后描述");
        LlmServiceInfoRespDTO detail = manageService.updateLlmServiceForOpenApi(1L, 2L, 3L, req);

        assertEquals("更新后描述", detail.getDescription());
        assertNotNull(detail.getApiKey());
        assertFalse(detail.getApiKey().contains("sk-existing-secret-8888"));

        InOrder order = inOrder(tenantAccess, userDirectory, llmServiceMapper, txManager);
        order.verify(tenantAccess).lockActiveTenantForShare(2L);
        order.verify(tenantAccess).requireMembership(1L, 2L);
        order.verify(userDirectory).lockActiveUserForShare(1L);
        order.verify(llmServiceMapper).lockByServiceId(2L, 3L);
        order.verify(llmServiceMapper).update(any(Wrapper.class));
        order.verify(txManager).commit(any());
    }

    @Test
    void disableAndEnableEnforceLockOrderAdminCheckClosedUserCheckAndConditionalUpdate() {
        // 1. 正常停用遵守全局锁序
        LlmServiceDO enabled = existingService(1, "enc-existing");
        when(llmServiceMapper.lockByServiceId(2L, 3L)).thenReturn(3L);
        when(llmServiceMapper.selectOne(any())).thenReturn(enabled);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(1);

        assertTrue(manageService.disableLlmService(1L, 2L, 3L));

        InOrder order = inOrder(tenantAccess, userDirectory, llmServiceMapper);
        order.verify(tenantAccess).lockActiveTenantForShare(2L);
        order.verify(tenantAccess).requireMembership(1L, 2L);
        order.verify(userDirectory).lockActiveUserForShare(1L);
        order.verify(llmServiceMapper).lockByServiceId(2L, 3L);
        order.verify(llmServiceMapper).update(any(Wrapper.class));

        // 2. MEMBER 拒绝（先于用户锁与服务锁）
        when(tenantAccess.requireMembership(20L, 2L)).thenReturn(new TenantMembershipSnapshot(20L, 2L, "MEMBER"));
        ClientException memberDenied = assertThrows(ClientException.class,
                () -> manageService.disableLlmService(20L, 2L, 3L));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(), memberDenied.getErrorCode());

        // 3. 已注销账号拒绝
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.empty());
        ClientException closed = assertThrows(ClientException.class,
                () -> manageService.enableLlmService(1L, 2L, 3L));
        assertEquals(UserErrorCodeEnum.USER_ACCOUNT_CLOSED.code(), closed.getErrorCode());

        // 4. 并发竞态下条件更新返回 0 行，复查识别已被并发停用 -> 409 LLM_HAS_BEEN_DISABLED
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(1L, "alice", "Alice", null, 1, 0, 2L)));
        LlmServiceDO concurrentDisabled = existingService(0, "enc-existing");
        when(llmServiceMapper.selectOne(any())).thenReturn(enabled, concurrentDisabled);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(0);
        ClientException conflict = assertThrows(ClientException.class,
                () -> manageService.disableLlmService(1L, 2L, 3L));
        assertEquals(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED.code(), conflict.getErrorCode());

        // 5. 并发启用竞态复查发现记录已删除 -> 404 LLM_SERVICE_IS_NOT_EXIST
        LlmServiceDO disabled = existingService(0, "enc-existing");
        when(llmServiceMapper.selectOne(any())).thenReturn(disabled, (LlmServiceDO) null);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(0);
        ClientException missing = assertThrows(ClientException.class,
                () -> manageService.enableLlmService(1L, 2L, 3L));
        assertEquals(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(), missing.getErrorCode());

        // 6. 并发启用竞态复查发现已被启用 -> 409 LLM_HAS_BEEN_ENABLED
        when(llmServiceMapper.selectOne(any())).thenReturn(disabled, existingService(1, "enc-existing"));
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(0);
        assertEquals(LlmManageErrorCodeEnum.LLM_HAS_BEEN_ENABLED.code(),
                assertThrows(ClientException.class, () -> manageService.enableLlmService(1L, 2L, 3L)).getErrorCode());

        // 7. 并发停用竞态复查发现记录已删除 -> 404 LLM_SERVICE_IS_NOT_EXIST
        when(llmServiceMapper.selectOne(any())).thenReturn(enabled, (LlmServiceDO) null);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(0);
        assertEquals(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(),
                assertThrows(ClientException.class, () -> manageService.disableLlmService(1L, 2L, 3L)).getErrorCode());

        // 8. 停用时账号已注销 -> USER_ACCOUNT_CLOSED；非法角色名 -> TENANT_PERMISSION_DENIED
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.empty());
        assertEquals(UserErrorCodeEnum.USER_ACCOUNT_CLOSED.code(),
                assertThrows(ClientException.class, () -> manageService.disableLlmService(1L, 2L, 3L)).getErrorCode());

        when(tenantAccess.requireMembership(21L, 2L)).thenReturn(new TenantMembershipSnapshot(21L, 2L, "BOGUS_ROLE"));
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> manageService.disableLlmService(21L, 2L, 3L)).getErrorCode());
        when(tenantAccess.requireMembership(22L, 2L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED.code(),
                assertThrows(ClientException.class, () -> manageService.disableLlmService(22L, 2L, 3L)).getErrorCode());
    }

    @Test
    void updateForOpenApiCoversClosedUserMissingAfterLockPlainKeyOverrideAndNullKey() {
        // 1. 更新时账号已注销 -> USER_ACCOUNT_CLOSED
        LlmServiceUpdateReqDTO req = new LlmServiceUpdateReqDTO();
        req.setDescription("x");
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.empty());
        assertEquals(UserErrorCodeEnum.USER_ACCOUNT_CLOSED.code(),
                assertThrows(ClientException.class, () -> manageService.updateLlmServiceForOpenApi(1L, 2L, 3L, req))
                        .getErrorCode());

        // 2. 更新落库后二次重查为空 -> LLM_SERVICE_IS_NOT_EXIST
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(1L, "alice", "Alice", null, 1, 0, 2L)));
        LlmServiceDO before = existingService(1, "enc-existing");
        when(llmServiceMapper.lockByServiceId(2L, 3L)).thenReturn(3L);
        when(llmServiceMapper.selectOne(any())).thenReturn(before, (LlmServiceDO) null);
        when(llmServiceMapper.update(any(Wrapper.class))).thenReturn(1);
        assertEquals(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST.code(),
                assertThrows(ClientException.class, () -> manageService.updateLlmServiceForOpenApi(1L, 2L, 3L, req))
                        .getErrorCode());

        // 3. 更新传入新明文 apiKey 时直接脱敏新密钥而不解密旧密文
        LlmServiceDO afterWithNewKey = existingService(1, "enc-new");
        when(aesUtil.encrypt("sk-brand-new-123456")).thenReturn("enc-new");
        when(llmServiceMapper.selectOne(any())).thenReturn(before, afterWithNewKey);
        when(capabilityMapper.selectList(any())).thenReturn(List.of());
        when(metadataService.tags(3L)).thenReturn(List.of());
        LlmServiceUpdateReqDTO keyChangeReq = new LlmServiceUpdateReqDTO();
        keyChangeReq.setApiKey("sk-brand-new-123456");
        LlmServiceInfoRespDTO updated = manageService.updateLlmServiceForOpenApi(1L, 2L, 3L, keyChangeReq);
        assertNotNull(updated.getApiKey());
        assertFalse(updated.getApiKey().contains("sk-brand-new-123456"));

        // 4. 无密钥服务（apiKey == null）更新返回 null apiKey
        LlmServiceDO noKeyBefore = existingService(1, null);
        LlmServiceDO noKeyAfter = existingService(1, null);
        when(llmServiceMapper.selectOne(any())).thenReturn(noKeyBefore, noKeyAfter);
        LlmServiceInfoRespDTO noKeyDetail = manageService.updateLlmServiceForOpenApi(1L, 2L, 3L, req);
        assertNull(noKeyDetail.getApiKey());

        // 5. 创建时操作人 username == null 回退为 "已注销用户"
        when(userDirectory.lockActiveUserForShare(1L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(1L, null, null, null, 1, 0, 2L)));
        when(llmServiceMapper.selectCount(any())).thenReturn(0L);
        when(llmServiceMapper.insert(any(LlmServiceDO.class))).thenReturn(1);
        LlmServiceInfoRespDTO created = manageService.addLlmServiceForOpenApi(1L, 2L, sampleAddRequest());
        assertEquals("已注销用户", created.getCreatedByUsername());
    }

    @Test
    void auditAccessPolicyAndServiceResolveStatelessRoleAndIsolateCacheParameters() {
        TenantAccessPort auditTenantAccess = mock(TenantAccessPort.class);
        LlmAuditLogMapper auditMapper = mock(LlmAuditLogMapper.class);
        UserDirectoryPort auditUserDirectory = mock(UserDirectoryPort.class);
        S3Client s3 = mock(S3Client.class);

        TenantSnapshot auditTenant = new TenantSnapshot(2L, "team", "TEAM",
                TenantPlanTier.STANDARD, 0L, 1L, 1, null, null, 0, 1, 1);
        LlmAuditAccessPolicy policy = new LlmAuditAccessPolicy(auditTenantAccess);
        LlmAuditService auditService = new LlmAuditService(auditTenantAccess, policy, auditMapper, auditUserDirectory, s3);

        // 1. contributeParameters：无状态 ADMIN vs MEMBER vs 非成员（ClientException）
        UserContext statelessAdmin = new UserContext().setUserId(100L);
        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "ADMIN"));
        List<Object> adminParams = new ArrayList<>();
        policy.contributeParameters(adminParams, new Object[]{statelessAdmin, 2L});

        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "MEMBER"));
        List<Object> memberParams = new ArrayList<>();
        policy.contributeParameters(memberParams, new Object[]{statelessAdmin, 2L});

        assertEquals(List.of(Map.of("resolvedRole", "ADMIN")), adminParams);
        assertEquals(List.of(Map.of("resolvedRole", "MEMBER")), memberParams);
        assertNotEquals(adminParams, memberParams);

        when(auditTenantAccess.requireMembership(100L, 999L))
                .thenThrow(new ClientException(TenantErrorCodeEnum.TENANT_NOT_JOINED));
        List<Object> nonMemberParams = new ArrayList<>();
        policy.contributeParameters(nonMemberParams, new Object[]{statelessAdmin, 999L});
        assertEquals(List.of(Map.of("resolvedRole", "NONE")), nonMemberParams);

        // 数据库故障不得被吞掉
        when(auditTenantAccess.requireMembership(100L, 888L))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        assertThrows(DataAccessResourceFailureException.class,
                () -> policy.contributeParameters(new ArrayList<>(), new Object[]{statelessAdmin, 888L}));

        // 2. 无状态 ADMIN（role == null）可以读取他人审计详情
        when(auditTenantAccess.requireContext(statelessAdmin, 2L)).thenReturn(auditTenant);
        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "ADMIN"));
        LlmAuditLogDO otherUserAudit = new LlmAuditLogDO();
        otherUserAudit.setId(55L);
        otherUserAudit.setTenantId(2L);
        otherUserAudit.setUserId(999L);
        otherUserAudit.setSource("API");
        otherUserAudit.setPromptObjectKey("p-key");
        otherUserAudit.setResponseObjectKey("r-key");
        when(auditMapper.selectOne(any())).thenReturn(otherUserAudit);
        when(s3.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenReturn(ResponseBytes.fromByteArray(GetObjectResponse.builder().build(),
                        "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));

        var detail = auditService.getAuditDetail(statelessAdmin, 2L, 55L);
        assertEquals(55L, detail.getId());
        assertEquals("{\"ok\":true}", detail.getPrompt());

        // 3. 无状态 MEMBER（role == null）查询他人审计详情返回 404 AUDIT_LOG_NOT_FOUND
        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "MEMBER"));
        when(auditMapper.selectOne(any())).thenReturn(null);
        ClientException notFound = assertThrows(ClientException.class,
                () -> auditService.getAuditDetail(statelessAdmin, 2L, 55L));
        assertEquals(LlmAuditErrorCodeEnum.AUDIT_LOG_NOT_FOUND.code(), notFound.getErrorCode());

        // 4. 无状态 MEMBER 列表查询强制限定本人（返回 200 本人列表）
        when(auditMapper.selectPage(any(), any())).thenReturn(new Page<>(1, 20, 0));
        var listResp = auditService.listAudit(statelessAdmin, 2L, 1, 20, 999L);
        assertEquals(0L, listResp.getTotal());

        // 5. LlmAuditAccessPolicy 防御分支：无效角色抛 TENANT_CONTEXT_MISMATCH，contributeParameters 边界早退与空白角色
        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "INVALID_ROLE"));
        assertEquals(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH.code(),
                assertThrows(ClientException.class, () -> policy.requireAuditAccess(statelessAdmin, 2L))
                        .getErrorCode());
        when(auditTenantAccess.requireMembership(100L, 2L)).thenReturn(null);
        assertEquals(TenantErrorCodeEnum.TENANT_CONTEXT_MISMATCH.code(),
                assertThrows(ClientException.class, () -> policy.requireAuditAccess(statelessAdmin, 2L))
                        .getErrorCode());

        List<Object> skipped = new ArrayList<>();
        policy.contributeParameters(skipped, null);
        policy.contributeParameters(skipped, new Object[]{statelessAdmin});
        policy.contributeParameters(skipped, new Object[]{"not-ctx", 2L});
        policy.contributeParameters(skipped, new Object[]{new UserContext().setUserId(100L).setRole("ADMIN"), 2L});
        policy.contributeParameters(skipped, new Object[]{new UserContext(), 2L});
        policy.contributeParameters(skipped, new Object[]{statelessAdmin, "not-long"});
        assertTrue(skipped.isEmpty());

        when(auditTenantAccess.requireMembership(100L, 2L))
                .thenReturn(new TenantMembershipSnapshot(100L, 2L, "  "));
        List<Object> blankParams = new ArrayList<>();
        policy.contributeParameters(blankParams, new Object[]{statelessAdmin, 2L});
        assertEquals(List.of(Map.of("resolvedRole", "NONE")), blankParams);
    }

    private LlmServiceAddReqDTO sampleAddRequest() {
        LlmServiceAddReqDTO req = new LlmServiceAddReqDTO();
        req.setName("gpt-4o-open");
        req.setProvider("openai");
        req.setApiUrl("https://api.openai.com/v1");
        req.setApiKey("sk-upstream-secret-9999");
        req.setModelName("gpt-4o");
        return req;
    }

    private LlmServiceDO existingService(int status, String encryptedKey) {
        LlmServiceDO serviceDO = LlmServiceDO.builder()
                .serviceId(3L)
                .tenantId(2L)
                .name("gpt-4o-open")
                .provider("openai")
                .apiUrl("https://api.openai.com/v1")
                .apiKey(encryptedKey)
                .credentialMode("API_KEY")
                .modelName("gpt-4o")
                .description("旧描述")
                .status(status)
                .createdBy(1L)
                .build();
        serviceDO.setCreateTime(new Date());
        return serviceDO;
    }
}
