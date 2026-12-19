package com.yonagi.verse.modules.identity.service;

import com.yonagi.verse.common.async.outbox.DomainEventOutboxMapper;
import com.yonagi.verse.common.async.outbox.DomainOutboxMetrics;
import com.yonagi.verse.common.async.outbox.ReliableDomainEventPublisherImpl;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageCostMapper;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageHourlyAggMapper;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageMapper;
import com.yonagi.verse.modules.usage.infra.mapper.TokenUsageOutboxMapper;
import com.yonagi.verse.modules.usage.infra.mapper.UsageCleanupMapper;
import com.yonagi.verse.modules.usage.service.DurableTokenUsageEventPublisher;
import com.yonagi.verse.modules.usage.service.UsageOutboxMetrics;
import com.yonagi.verse.modules.usage.service.UsageOutboxStager;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import com.yonagi.verse.modules.identity.infra.mapper.UserSecurityGuardMapper;
import com.yonagi.verse.modules.identity.job.UserClosedCleanupJob;
import com.yonagi.verse.modules.tenant.infra.mapper.TenantMapper;
import com.yonagi.verse.modules.tenant.infra.mapper.UserTenantMapper;
import com.yonagi.verse.modules.tenant.service.TenantAdminTransferService;
import com.yonagi.verse.modules.tenant.service.TenantCrudService;
import com.yonagi.verse.modules.tenant.service.UserTenantService;
import com.yonagi.verse.modules.llm.service.LlmManageService;
import com.yonagi.verse.modules.usage.service.UsageProjectionService;
import com.yonagi.verse.modules.apikey.infra.mapper.ApiKeyMapper;
import com.yonagi.verse.modules.apikey.service.ApiKeyService;
import org.junit.jupiter.api.Tag;

import com.yonagi.verse.support.MySqlTestDatabase;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.yonagi.verse.common.async.api.ReliableDomainEventPublisher;
import com.yonagi.verse.modules.tenant.service.TenantActivityRecorder;
import com.yonagi.verse.modules.identity.api.UserClosedEvent;
import com.yonagi.verse.modules.usage.api.TokenUsageEvent;
import com.yonagi.verse.modules.usage.service.TokenUsageEventHandler;
import com.yonagi.verse.modules.usage.api.UsageOutboxProperties;
import com.yonagi.verse.modules.usage.api.CostStatus;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.common.persistence.VerseMetaObjectHandler;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.async.outbox.DomainEventOutboxDO;
import com.yonagi.verse.modules.identity.web.dto.ConfirmCloseAccountReqDTO;
import com.yonagi.verse.modules.tenant.web.dto.TenantCreateReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserSendingPhoneCodeReqDTO;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.usage.api.CostResult;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用隔离 MySQL 临时库验证事务、并发锁和清理契约。 */
@Tag("integration")
public class UserAccountClosureIntegrationTest {
    private MySqlTestDatabase database;
    private JdbcTemplate jdbc;
    private SqlSessionTemplate session;
    private DataSourceTransactionManager manager;
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private UserMapper users;
    private ApiKeyMapper keys;
    private LlmServiceMapper models;
    private DomainEventOutboxMapper outbox;
    private ReliableDomainEventPublisher events;
    private UserAccountClosureService account;
    private UserPasswordService passwordService;
    private UserClosedEventHandler handler;
    private UserAccountCleanupService cleanup;
    private final LocalDateTime bucket = LocalDateTime.of(2026, 10, 1, 10, 0);

    @BeforeEach
    void setUp() throws Exception {
        database = MySqlTestDatabase.create();
        jdbc = new JdbcTemplate(database);
        String schema = Files.readString(Path.of("src/main/resources/schema.sql"));
        for (String table : List.of("t_user", "t_tenant", "t_user_tenant", "t_api_key", "t_llm_service",
                "t_token_usage", "t_token_usage_cost", "t_token_usage_hourly_agg", "t_token_usage_outbox",
                "t_domain_event_outbox", "t_usage_projection_guard")) {
            var matcher = Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS `?" + Pattern.quote(table) + "`?\\s*\\(.*?;").matcher(schema);
            assertTrue(matcher.find(), table);
            String ddl = matcher.group();
            try (var connection = database.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8)));
            }
        }
        jdbc.update("INSERT INTO t_usage_projection_guard VALUES(1)");
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        GlobalConfig globalConfig = GlobalConfigUtils.defaults().setMetaObjectHandler(new VerseMetaObjectHandler());
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        for (Class<?> type : List.of(UserMapper.class, ApiKeyMapper.class, LlmServiceMapper.class,
                TenantMapper.class, UserTenantMapper.class, TokenUsageMapper.class, TokenUsageCostMapper.class,
                TokenUsageOutboxMapper.class, TokenUsageHourlyAggMapper.class, UsageCleanupMapper.class, DomainEventOutboxMapper.class)) {
            configuration.addMapper(type);
        }
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(database); factory.setConfiguration(configuration);
        factory.setGlobalConfig(globalConfig);
        session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        manager = new DataSourceTransactionManager(database);
        users = session.getMapper(UserMapper.class); keys = session.getMapper(ApiKeyMapper.class);
        models = session.getMapper(LlmServiceMapper.class); outbox = spy(session.getMapper(DomainEventOutboxMapper.class));
        events = transactional(new ReliableDomainEventPublisherImpl(outbox, mock(DomainOutboxMetrics.class)));
        StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        when(redis.opsForValue().get(anyString())).thenReturn("123456");
        when(redis.opsForValue().setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        dependencies.put(StringRedisTemplate.class, redis);
        dependencies.put(UserMapper.class, users);
        dependencies.put(com.yonagi.verse.modules.identity.api.UserDirectoryPort.class,
                new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users));
        dependencies.put(TenantMapper.class, session.getMapper(TenantMapper.class));
        dependencies.put(UserTenantMapper.class, session.getMapper(UserTenantMapper.class));
        dependencies.put(ApiKeyMapper.class, keys);
        dependencies.put(LlmServiceMapper.class, models);
        dependencies.put(ReliableDomainEventPublisher.class, events);
        var memberships = transactional(bean(UserTenantService.class));
        dependencies.put(UserTenantService.class, memberships);
        var tenants = transactional(bean(TenantCrudService.class));
        dependencies.put(TenantCrudService.class, tenants);
        var skillCleanup = mock(com.yonagi.verse.modules.skillhub.service.SkillAccountCleanupService.class);
        when(skillCleanup.isComplete(anyLong())).thenReturn(true);
        var skillParticipant = new com.yonagi.verse.modules.skillhub.service.SkillAccountClosureParticipant(skillCleanup);
        var tenantParticipant = new com.yonagi.verse.modules.tenant.infra.adapter.TenantAccountClosureSyncParticipant(tenants, memberships);
        dependencies.put(com.yonagi.verse.modules.identity.api.PersonalTenantProvisioner.class,
                new com.yonagi.verse.modules.tenant.infra.adapter.TenantPersonalProvisionerAdapter(tenants));
        dependencies.put(com.yonagi.verse.modules.identity.api.UserRegistrationWelcomeNotifier.class,
                new com.yonagi.verse.modules.notification.infra.adapter.UserRegistrationWelcomeNotificationAdapter(events));
        var accountSupport = bean(UserAccountSupport.class);
        dependencies.put(UserAccountSupport.class, accountSupport);
        account = transactional(bean(UserAccountClosureService.class, Map.of(
                com.yonagi.verse.modules.identity.api.AccountClosureSyncParticipant.class, List.of(tenantParticipant, skillParticipant))));
        passwordService = transactional(bean(UserPasswordService.class));
        when(((VerificationSmsService) dependencies.get(VerificationSmsService.class)).sendAccountClosure(1L, "13800138000"))
                .thenReturn(true);
        when(((AesUtil) dependencies.get(AesUtil.class)).decrypt("encrypted-phone")).thenReturn("13800138000");
        // 安全域的外围行为继续隔离，注销持有的用户行锁使用真实数据库实现。
        when(((UserSecurityGuardMapper) dependencies.get(UserSecurityGuardMapper.class)).lockUser(anyLong()))
                .thenAnswer(invocation -> users.lockResourceOwner(invocation.getArgument(0)));
        var api = transactional(bean(ApiKeyService.class));
        var llms = transactional(bean(LlmManageService.class));
        var usageCleanup = transactional(new com.yonagi.verse.modules.usage.infra.adapter.UsageAccountCleanupAdapter(
                session.getMapper(UsageCleanupMapper.class), session.getMapper(TokenUsageHourlyAggMapper.class),
                mock(com.yonagi.verse.modules.usage.service.UserModelUsageCleanupService.class)));
        cleanup = transactional(new UserAccountCleanupService(users, usageCleanup, events, outbox,
                List.of(usageCleanup, mock(com.yonagi.verse.modules.budget.service.useralert.UserCostAlertCleanupService.class)),
                List.of(skillParticipant)));
        handler = new UserClosedEventHandler(users, List.of(
                new com.yonagi.verse.modules.apikey.infra.adapter.ApiKeyUserClosedAsyncCleaner(api),
                new com.yonagi.verse.modules.tenant.infra.adapter.TenantUserClosedAsyncCleaner(memberships, tenants),
                new com.yonagi.verse.modules.llm.infra.adapter.LlmUserClosedAsyncCleaner(llms)), cleanup);
        seedResources();
    }

    private <T> T bean(Class<T> type) throws Exception {
        return bean(type, Map.of());
    }

    private <T> T bean(Class<T> type, Map<Class<?>, List<?>> lists) throws Exception {
        var constructor = type.getConstructors()[0];
        var params = constructor.getParameters();
        Object[] arguments = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            Class<?> paramType = params[i].getType();
            if (paramType == List.class && params[i].getParameterizedType() instanceof java.lang.reflect.ParameterizedType pt) {
                Class<?> elemType = (Class<?>) pt.getActualTypeArguments()[0];
                arguments[i] = lists.getOrDefault(elemType, List.of());
            } else {
                arguments[i] = dependencies.computeIfAbsent(paramType, key -> mock(key));
            }
        }
        return type.cast(constructor.newInstance(arguments));
    }

    @SuppressWarnings("unchecked")
    private <T> T transactional(T target) {
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return (T) factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        if (database != null) database.close();
    }

    private void seedResources() {
        for (int user : List.of(1, 2)) {
            jdbc.update("INSERT INTO t_user(user_id,username,nickname,password,email,email_hash,phone_hash,last_active_tenant_id) "
                    + "VALUES (?, ?, '测试用户','hash','encrypted',?, ?,20)", user, "user" + user, "email" + user, "phone" + user);
        }
        jdbc.update("UPDATE t_user SET phone='encrypted-phone' WHERE user_id=1");
        jdbc.update("INSERT INTO t_tenant(tenant_id,name,type,owner_id) VALUES (10,'本人个人','PERSONAL',1),(11,'他人个人','PERSONAL',2),(20,'团队','TEAM',1)");
        jdbc.update("INSERT INTO t_user_tenant(user_id,tenant_id,role,joined_at,favorite,pinned) VALUES (1,10,'SUPER_ADMIN',CURRENT_TIMESTAMP,1,1),(1,20,'ADMIN',CURRENT_TIMESTAMP,1,1),(2,20,'ADMIN',CURRENT_TIMESTAMP,1,1)");
        jdbc.update("INSERT INTO t_api_key(api_key_id,user_id,tenant_id,api_key,key_prefix) VALUES (101,1,10,'key101','sk_one'),(102,1,20,'key102','sk_two'),(103,2,20,'key103','sk_other')");
        jdbc.update("INSERT INTO t_llm_service(service_id,tenant_id,name,provider,api_url,api_key,model_name,created_by) VALUES (201,10,'personal','openai','url','secret','model',1),(202,20,'shared','openai','url','secret','model',1),(203,20,'other','openai','url','secret','model',2)");
        jdbc.update("INSERT INTO t_llm_service(service_id,tenant_id,name,provider,api_key,created_by,del_flag,status) VALUES(204,10,'personal','openai','old-secret',1,1,0)");
        insertUsage(1, 1); insertUsage(2, 1);
    }

    private void insertUsage(long userId, int count) {
        for (int n = 0; n < count; n++) {
            String event = "usage-" + userId + "-" + UUID.randomUUID();
            jdbc.update("INSERT INTO t_token_usage(user_id,tenant_id,api_key_id,service_id,model,event_id,request_started_at) VALUES (?,20,103,203,'model',?,?)", userId, event, bucket);
            Long id = jdbc.queryForObject("SELECT id FROM t_token_usage WHERE event_id=?", Long.class, event);
            jdbc.update("INSERT INTO t_token_usage_cost(usage_id,cost_status) VALUES (?,'UNPRICED')", id);
            jdbc.update("INSERT INTO t_token_usage_outbox(event_id,user_id,tenant_id,event_type,message_key,payload_json,next_retry_at) VALUES (?, ?,20,'TOKEN_USAGE','key','{}',CURRENT_TIMESTAMP)", event, userId);
        }
        jdbc.update("INSERT IGNORE INTO t_token_usage_hourly_agg(tenant_id,user_id,api_key_id,service_id,model,bucket_start) VALUES (20,?,103,203,'model',?)", userId, bucket);
    }

    private void close() {
        ConfirmCloseAccountReqDTO request = new ConfirmCloseAccountReqDTO(); request.setCode("123456");
        assertTrue(account.confirmCloseAccount(1L, request));
    }

    private long scalar(String sql) { return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class)); }

    private void makeUserTeamOwner() {
        jdbc.update("UPDATE t_tenant SET owner_id=1,name='研发团队' WHERE tenant_id=20");
        jdbc.update("UPDATE t_user_tenant SET role=CASE WHEN user_id=1 THEN 'SUPER_ADMIN' ELSE 'ADMIN' END WHERE tenant_id=20");
    }

    @Test
    void allClosureEntrypointsListOnlyTeamsRequiringHandoverWithoutSideEffects() {
        makeUserTeamOwner();
        jdbc.update("INSERT INTO t_tenant(tenant_id,name,type,owner_id,status,del_flag) VALUES (30,'已停用团队','TEAM',1,0,0),(31,'数据团队','TEAM',1,1,0),(32,'单人团队','TEAM',1,1,0),(40,'已删除团队','TEAM',1,1,1),(50,'已退出团队','TEAM',1,1,0),(60,'他人团队','TEAM',2,1,0)");
        jdbc.update("INSERT INTO t_user_tenant(user_id,tenant_id,role,left_at) VALUES (1,30,'SUPER_ADMIN',NULL),(2,30,'MEMBER',NULL),(1,31,'SUPER_ADMIN',NULL),(2,31,'MEMBER',NULL),(1,32,'SUPER_ADMIN',NULL),(1,40,'SUPER_ADMIN',NULL),(1,50,'SUPER_ADMIN',CURRENT_TIMESTAMP),(2,60,'SUPER_ADMIN',NULL)");
        StringRedisTemplate redis = (StringRedisTemplate) dependencies.get(StringRedisTemplate.class);
        clearInvocations(redis);
        for (Runnable attempt : List.<Runnable>of(() -> account.prepareCloseAccount(1L),
                () -> account.closeAccountSendCode(1L), this::close)) {
            ClientException failure = assertThrows(ClientException.class, attempt::run);
            assertEquals("B000224", failure.getErrorCode());
            assertEquals("您仍担任以下团体租户的超级管理员，请先完成租户交接后再注销：研发团队、数据团队", failure.getErrorMessage());
        }
        verifyNoInteractions(redis);
        verifyNoInteractions(dependencies.get(VerificationSmsService.class));
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT del_flag FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM t_api_key WHERE user_id=1 AND status=1"));
    }

    @Test
    void sendsOnlyAfterEligibilityAndUsesStoredClosurePhone() {
        var sms = (VerificationSmsService) dependencies.get(VerificationSmsService.class);
        assertTrue(account.closeAccountSendCode(1L));
        verify(sms).sendAccountClosure(1L, "13800138000");
        clearInvocations(sms);
        var request = new UserSendingPhoneCodeReqDTO(); request.setPhone("13800138000");
        var aes = (AesUtil) dependencies.get(AesUtil.class);
        when(aes.hashForLookup("13800138000")).thenReturn("phone1");
        when(sms.sendPasswordReset("13800138000")).thenReturn(true);
        assertTrue(passwordService.sendingPhoneCode(request));
        verify(sms).sendPasswordReset("13800138000");
        clearInvocations(sms);
        request.setPhone("13900139000");
        when(aes.hashForLookup("13900139000")).thenReturn("not-registered");
        assertThrows(ClientException.class, () -> passwordService.sendingPhoneCode(request));
        verifyNoInteractions(sms);
    }

    @Test
    void disabledTeamDoesNotBlockAnyClosureEntrypoint() {
        makeUserTeamOwner();
        jdbc.update("UPDATE t_tenant SET status=0 WHERE tenant_id=20");

        assertNotNull(account.prepareCloseAccount(1L));
        assertTrue(account.closeAccountSendCode(1L));
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));

        close();
        assertEquals(2, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT del_flag FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_domain_event_outbox WHERE event_type='USER_CLOSED'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=20 AND status=0 AND del_flag=0 AND owner_id=1"));
    }

    @ParameterizedTest
    @CsvSource({"false,1", "true,1", "false,0", "true,0"})
    void soleRemainingTeamMemberDoesNotBlockAnyClosureEntrypoint(boolean hasDepartedMember, int tenantStatus) {
        makeUserTeamOwner();
        jdbc.update("UPDATE t_tenant SET status=? WHERE tenant_id=20", tenantStatus);
        if (hasDepartedMember) {
            jdbc.update("UPDATE t_user_tenant SET left_at=CURRENT_TIMESTAMP WHERE user_id=2 AND tenant_id=20");
        } else {
            jdbc.update("DELETE FROM t_user_tenant WHERE user_id=2 AND tenant_id=20");
        }
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE tenant_id=20 AND left_at IS NULL"));

        assertNotNull(account.prepareCloseAccount(1L));
        assertTrue(account.closeAccountSendCode(1L));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        close();
        assertEquals(2, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT del_flag FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_domain_event_outbox WHERE event_type='USER_CLOSED'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=20 AND status=0 AND del_flag=1"));
        handler.onEvent(UserClosedEvent.initial(1L));
        assertNotNull(users.selectCleanupState(1L).getResourceCleanupAt());
    }

    @Test
    void confirmationRechecksOtherMembersAfterSingleMemberPrepareSucceeded() {
        makeUserTeamOwner();
        jdbc.update("DELETE FROM t_user_tenant WHERE user_id=2 AND tenant_id=20");
        assertNotNull(account.prepareCloseAccount(1L));
        assertTrue(account.closeAccountSendCode(1L));
        jdbc.update("INSERT INTO t_user_tenant(user_id,tenant_id,role) VALUES(2,20,'MEMBER')");

        ClientException failure = assertThrows(ClientException.class, this::close);
        assertEquals("B000224", failure.getErrorCode());
        assertEquals("您仍担任以下团体租户的超级管理员，请先完成租户交接后再注销：研发团队", failure.getErrorMessage());
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        verify((StringRedisTemplate) dependencies.get(StringRedisTemplate.class), never()).delete(
                com.yonagi.verse.common.constant.RedisKeyConstant.USER_CLOSE_ACCOUNT_SENDING_CODE_KEY + 1);
    }

    @Test
    void confirmationRechecksRolesEvenWhenPrepareAndCodeSendingAlreadySucceeded() {
        assertNotNull(account.prepareCloseAccount(1L));
        assertTrue(account.closeAccountSendCode(1L));
        makeUserTeamOwner();
        ClientException failure = assertThrows(ClientException.class, this::close);
        assertEquals("B000224", failure.getErrorCode());
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        verify((StringRedisTemplate) dependencies.get(StringRedisTemplate.class), never()).delete(
                com.yonagi.verse.common.constant.RedisKeyConstant.USER_CLOSE_ACCOUNT_SENDING_CODE_KEY + 1);
    }

    @Test
    void transferringSuperAdminAllowsOldOwnerToCloseAndPreservesNewOwner() {
        makeUserTeamOwner();
        assertThrows(ClientException.class, this::close);
        var transfer = transactional(new TenantAdminTransferService(session.getMapper(TenantMapper.class),
                session.getMapper(UserTenantMapper.class), new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users), mock(TenantActivityRecorder.class)));
        assertTrue(transfer.transfer(1L,20L,2L));
        assertNotNull(account.prepareCloseAccount(1L));
        close(); handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(2, scalar("SELECT owner_id FROM t_tenant WHERE tenant_id=20"));
        assertEquals(1, scalar("SELECT status FROM t_tenant WHERE tenant_id=20"));
        assertEquals("SUPER_ADMIN", jdbc.queryForObject("SELECT role FROM t_user_tenant WHERE user_id=2 AND tenant_id=20", String.class));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=2 AND tenant_id=20 AND left_at IS NULL"));
        assertNotNull(keys.selectAuthState(103L,"key103"));
    }

    @Test
    void leftAndDeletedTeamsDoNotBlockPersonalSuperAdminFromClosing() {
        makeUserTeamOwner();
        jdbc.update("UPDATE t_user_tenant SET left_at=CURRENT_TIMESTAMP WHERE user_id=1 AND tenant_id=20");
        jdbc.update("INSERT INTO t_tenant(tenant_id,name,type,owner_id,del_flag) VALUES(30,'历史团队','TEAM',1,1)");
        jdbc.update("INSERT INTO t_user_tenant(user_id,tenant_id,role) VALUES(1,30,'SUPER_ADMIN')");
        assertNotNull(account.prepareCloseAccount(1L));
        close();
        assertEquals(2, scalar("SELECT status FROM t_user WHERE user_id=1"));
    }

    private void makeOtherUserTeamOwner() {
        jdbc.update("UPDATE t_tenant SET owner_id=2 WHERE tenant_id=20");
        jdbc.update("UPDATE t_user_tenant SET role=CASE WHEN user_id=2 THEN 'SUPER_ADMIN' ELSE 'ADMIN' END WHERE tenant_id=20");
    }

    private static void awaitSignal(CountDownLatch signal) {
        try { assertTrue(signal.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
    }

    @Test
    void closingFirstRejectsConcurrentHandoverToTheClosingUser() throws Exception {
        makeOtherUserTeamOwner();
        CountDownLatch start = new CountDownLatch(1), targetLockRequested = new CountDownLatch(1);
        UserMapper transferUsers = spy(users);
        doAnswer(invocation -> {
            targetLockRequested.countDown();
            return users.selectActiveUserForUpdate(1L);
        }).when(transferUsers).selectActiveUserForUpdate(1L);
        var transfer = transactional(new TenantAdminTransferService(session.getMapper(TenantMapper.class),
                session.getMapper(UserTenantMapper.class), new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(transferUsers), mock(TenantActivityRecorder.class)));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var handover = executor.submit(() -> {
                awaitSignal(start);
                return assertThrows(ClientException.class, () -> transfer.transfer(2L,20L,1L));
            });
            TransactionTemplate closing = new TransactionTemplate(manager);
            closing.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            closing.executeWithoutResult(ignored -> {
                users.lockResourceOwner(1L);
                start.countDown();
                awaitSignal(targetLockRequested);
                close();
            });
            assertEquals("B000340", handover.get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertEquals(2, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(2, scalar("SELECT owner_id FROM t_tenant WHERE tenant_id=20"));
        assertEquals("ADMIN", jdbc.queryForObject("SELECT role FROM t_user_tenant WHERE user_id=1 AND tenant_id=20", String.class));
    }

    @Test
    void handoverFirstMakesWaitingClosureRecheckAndRejectNewSuperAdmin() throws Exception {
        makeOtherUserTeamOwner();
        CountDownLatch targetLocked = new CountDownLatch(1), closingRequested = new CountDownLatch(1), release = new CountDownLatch(1);
        UserMapper transferUsers = spy(users);
        doAnswer(invocation -> {
            var target = users.selectActiveUserForUpdate(1L);
            targetLocked.countDown();
            awaitSignal(release);
            return target;
        }).when(transferUsers).selectActiveUserForUpdate(1L);
        var transfer = transactional(new TenantAdminTransferService(session.getMapper(TenantMapper.class),
                session.getMapper(UserTenantMapper.class), new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(transferUsers), mock(TenantActivityRecorder.class)));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var handover = executor.submit(() -> transfer.transfer(2L,20L,1L));
            awaitSignal(targetLocked);
            var closing = executor.submit(() -> {
                closingRequested.countDown();
                return assertThrows(ClientException.class, this::close);
            });
            awaitSignal(closingRequested);
            assertThrows(TimeoutException.class, () -> closing.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(handover.get(5, TimeUnit.SECONDS));
            assertEquals("B000224", closing.get(5, TimeUnit.SECONDS).getErrorCode());
        } finally { release.countDown(); }
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT owner_id FROM t_tenant WHERE tenant_id=20"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
    }

    @Test
    void closingFirstRejectsJoiningBeforeAsyncCleanup() throws Exception {
        makeUserTeamOwner();
        jdbc.update("DELETE FROM t_user_tenant WHERE user_id=2 AND tenant_id=20");
        CountDownLatch closureStaged = new CountDownLatch(1), joinRequested = new CountDownLatch(1);
        UserTenantMapper joiningMapper = spy(session.getMapper(UserTenantMapper.class));
        doAnswer(invocation -> {
            joinRequested.countDown();
            return session.getMapper(UserTenantMapper.class).lockActiveJoiningTenant(20L);
        }).when(joiningMapper).lockActiveJoiningTenant(20L);
        UserTenantService joining = transactional(new UserTenantService(joiningMapper,
                (StringRedisTemplate) dependencies.get(StringRedisTemplate.class)));
        doAnswer(invocation -> {
            closureStaged.countDown();
            awaitSignal(joinRequested);
            return session.getMapper(DomainEventOutboxMapper.class).insert(invocation.getArgument(0));
        }).when(outbox).insert(any(DomainEventOutboxDO.class));

        try (var executor = Executors.newFixedThreadPool(2)) {
            var closure = executor.submit(this::close);
            awaitSignal(closureStaged);
            var join = executor.submit(() -> assertThrows(ClientException.class,
                    () -> joining.createUserTenant(2L, 20L, "MEMBER")));
            closure.get(5, TimeUnit.SECONDS);
            assertEquals(TenantErrorCodeEnum.TENANT_NOT_EXIST.code(), join.get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertEquals(2, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=20 AND status=0 AND del_flag=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=2 AND tenant_id=20"));
        assertNull(users.selectCleanupState(1L).getResourceCleanupAt());
    }

    @Test
    void joiningFirstMakesClosureRejectWithoutDeletingTeam() throws Exception {
        makeUserTeamOwner();
        jdbc.update("DELETE FROM t_user_tenant WHERE user_id=2 AND tenant_id=20");
        CountDownLatch closingRequested = new CountDownLatch(1);
        UserTenantService memberships = (UserTenantService) dependencies.get(UserTenantService.class);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var closure = new TransactionTemplate(manager).execute(ignored -> {
                assertTrue(memberships.createUserTenant(2L, 20L, "MEMBER"));
                var pending = executor.submit(() -> {
                    closingRequested.countDown();
                    return assertThrows(ClientException.class, this::close);
                });
                awaitSignal(closingRequested);
                assertThrows(TimeoutException.class, () -> pending.get(200, TimeUnit.MILLISECONDS));
                return pending;
            });
            assertEquals("B000224", Objects.requireNonNull(closure).get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=20 AND status=1 AND del_flag=0"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE tenant_id=20 AND left_at IS NULL"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
    }

    @Test
    void historicalCleanupDeletesOwnedTeamsWithoutOtherMembersAndPreservesSharedTeams() {
        makeUserTeamOwner();
        jdbc.update("UPDATE t_tenant SET status=0 WHERE tenant_id=20");
        jdbc.update("UPDATE t_user_tenant SET left_at=CURRENT_TIMESTAMP WHERE user_id=2 AND tenant_id=20");
        jdbc.update("INSERT INTO t_tenant(tenant_id,name,type,owner_id) VALUES(30,'多人团队','TEAM',1),(40,'他人单人团队','TEAM',2)");
        jdbc.update("INSERT INTO t_user_tenant(user_id,tenant_id,role) VALUES(1,30,'SUPER_ADMIN'),(2,30,'MEMBER'),(2,40,'SUPER_ADMIN')");
        jdbc.update("UPDATE t_user SET status=2,del_flag=1 WHERE user_id=1");
        handler.onEvent(UserClosedEvent.initial(1L));
        handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=10 AND status=0 AND del_flag=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=20 AND status=0 AND del_flag=1"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id IN (30,40) AND status=1 AND del_flag=0"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=2 AND tenant_id=30 AND left_at IS NULL"));
        assertNotNull(users.selectCleanupState(1L).getResourceCleanupAt());
    }

    @Test
    void teamCreatedBeforeUserLockRequiresRetryAndPreservesVerificationCode() throws Exception {
        makeOtherUserTeamOwner();
        CountDownLatch userLockRequested = new CountDownLatch(1), created = new CountDownLatch(1);
        doAnswer(invocation -> {
            userLockRequested.countDown();
            awaitSignal(created);
            return users.lockResourceOwner(1L);
        }).when((UserSecurityGuardMapper) dependencies.get(UserSecurityGuardMapper.class)).lockUser(1L);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var closure = executor.submit(() -> assertThrows(ClientException.class, this::close));
            awaitSignal(userLockRequested);
            try {
                TenantCreateReqDTO request = new TenantCreateReqDTO(); request.setName("并发创建团队");
                assertTrue(((TenantCrudService) dependencies.get(TenantCrudService.class)).createTenant(1L, request));
            } finally {
                created.countDown();
            }
            assertEquals("B000225", closure.get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE owner_id=1 AND type='TEAM' AND status=1 AND del_flag=0"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        verify((StringRedisTemplate) dependencies.get(StringRedisTemplate.class), never()).delete(
                com.yonagi.verse.common.constant.RedisKeyConstant.USER_CLOSE_ACCOUNT_SENDING_CODE_KEY + 1);
    }

    @Test
    void membershipCanRejoinWhileActiveButCannotBeRestoredAfterClosure() {
        UserTenantService memberships = (UserTenantService) dependencies.get(UserTenantService.class);
        jdbc.update("UPDATE t_user_tenant SET left_at=CURRENT_TIMESTAMP WHERE user_id=1 AND tenant_id=20");
        assertTrue(memberships.createUserTenant(1L, 20L, "MEMBER"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=1 AND tenant_id=20 AND left_at IS NULL"));
        close();
        handler.onEvent(UserClosedEvent.initial(1L));
        assertThrows(ClientException.class, () -> memberships.createUserTenant(1L, 20L, "MEMBER"));
        assertThrows(ClientException.class, () -> memberships.createUserTenant(2L, 10L, "MEMBER"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=1 AND left_at IS NULL"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=2 AND tenant_id=10"));
    }

    @Test
    void closureAtomicallySchedulesCleanupAndInvalidatesKeysBeforeConsumerRuns() {
        assertNotNull(keys.selectAuthState(102L, "key102"));
        assertEquals(1, models.countCallableService(20L, 202L));
        close();
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_domain_event_outbox WHERE event_type='USER_CLOSED'"));
        assertEquals(1, scalar("SELECT status FROM t_api_key WHERE api_key_id=102"));
        assertNull(keys.selectAuthState(102L, "key102"));
        assertEquals(0, models.countCallableService(20L, 202L));
        handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_api_key WHERE user_id=1 AND status<>0"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_user_tenant WHERE user_id=1 AND (left_at IS NULL OR favorite<>0 OR pinned<>0)"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id=10 AND status=0 AND del_flag=1"));
        assertEquals(1, scalar("SELECT status FROM t_tenant WHERE tenant_id=20"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_llm_service WHERE created_by=1 AND (status<>0 OR del_flag<>1 OR api_key<>'')"));
        for (String table : List.of("t_token_usage", "t_token_usage_hourly_agg", "t_token_usage_outbox")) {
            assertEquals(0, scalar("SELECT COUNT(*) FROM " + table + " WHERE user_id=1"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM " + table + " WHERE user_id=2"));
        }
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_token_usage_cost"));
        assertEquals(1, scalar("SELECT status FROM t_api_key WHERE user_id=2"));
        assertEquals(1, models.countCallableService(20L, 203L));
        LocalDateTime completed = users.selectCleanupState(1L).getResourceCleanupAt();
        assertNotNull(completed);
        handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(completed, users.selectCleanupState(1L).getResourceCleanupAt());
    }

    @Test
    void failedOutboxStagingRollsBackClosure() {
        makeUserTeamOwner();
        jdbc.update("DELETE FROM t_user_tenant WHERE user_id=2 AND tenant_id=20");
        doThrow(new IllegalStateException("outbox unavailable")).when(outbox).insert(any(DomainEventOutboxDO.class));
        assertThrows(IllegalStateException.class, this::close);
        assertEquals(1, scalar("SELECT status FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT del_flag FROM t_user WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM t_tenant WHERE tenant_id IN (10,20) AND status=1 AND del_flag=0"));
        assertNotNull(keys.selectAuthState(102L, "key102"));
    }

    @Test
    void boundedBatchesContinueAtomicallyAndDoNotMarkCompletionEarly() {
        insertUsage(1, 500); close();
        handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_token_usage WHERE user_id=1"));
        assertNull(users.selectCleanupState(1L).getResourceCleanupAt());
        String payload = jdbc.queryForObject("SELECT payload_json FROM t_domain_event_outbox WHERE event_id<>?", String.class, UserClosedEvent.initialId(1L));
        handler.onEvent(JSON.parseObject(payload, UserClosedEvent.class));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_token_usage WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_token_usage_cost"));
        assertNotNull(users.selectCleanupState(1L).getResourceCleanupAt());
        assertEquals(2, scalar("SELECT COUNT(*) FROM t_domain_event_outbox WHERE reconciled_at IS NOT NULL"));
    }

    @Test
    void continuationFailureRollsBackBatchAndCanBeRetried() {
        insertUsage(1, 500); close();
        doThrow(new IllegalStateException("next event unavailable")).when(outbox).insert(any(DomainEventOutboxDO.class));
        assertThrows(IllegalStateException.class, () -> handler.onEvent(UserClosedEvent.initial(1L)));
        assertEquals(501, scalar("SELECT COUNT(*) FROM t_token_usage WHERE user_id=1"));
        assertEquals(502, scalar("SELECT COUNT(*) FROM t_token_usage_cost"));
        assertNull(users.selectCleanupState(1L).getResourceCleanupAt());
        doCallRealMethod().when(outbox).insert(any(DomainEventOutboxDO.class));
        handler.onEvent(UserClosedEvent.initial(1L));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_token_usage WHERE user_id=1"));
    }

    @Test
    void historicalClosuresAreScheduledOnceAndActiveUsersAreProtected() {
        assertThrows(IllegalStateException.class, () -> handler.onEvent(UserClosedEvent.initial(1L)));
        assertEquals(1, scalar("SELECT status FROM t_api_key WHERE api_key_id=102"));
        jdbc.update("UPDATE t_user SET status=2,del_flag=1 WHERE user_id=1");
        var job = new UserClosedCleanupJob(users, cleanup);
        job.backfill(); job.backfill();
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
        handler.onEvent(UserClosedEvent.initial(1L));
        jdbc.update("DELETE FROM t_domain_event_outbox");
        job.backfill();
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_domain_event_outbox"));
    }

    @Test
    void lateUsageAndProjectionRebuildCannotResurrectDeletedStatistics() {
        close(); handler.onEvent(UserClosedEvent.initial(1L));
        TokenUsageEvent event = new TokenUsageEvent();
        event.setUserId(1L); event.setTenantId(20L); event.setApiKeyId(102L); event.setServiceId(202L);
        event.setModel("shared"); event.setStatus("SUCCESS"); event.setUsageSource("EXACT");
        event.setRequestStartedAt(Instant.now()); event.setCostResult(CostResult.of(CostStatus.UNPRICED));
        var userDir = new com.yonagi.verse.modules.identity.infra.adapter.UserDirectoryAdapter(users);
        var consumer = transactional(new TokenUsageEventHandler(session.getMapper(TokenUsageMapper.class), session.getMapper(TokenUsageCostMapper.class), userDir, mock(com.yonagi.verse.modules.usage.service.UserModelUsageProjectionService.class)));
        consumer.onEvent(event);
        transactional(new DurableTokenUsageEventPublisher(session.getMapper(TokenUsageOutboxMapper.class), new UsageOutboxProperties(), mock(UsageOutboxMetrics.class), userDir)).publish(event);
        new TransactionTemplate(manager).executeWithoutResult(ignored -> new UsageOutboxStager(session.getMapper(TokenUsageOutboxMapper.class), new UsageOutboxProperties(), userDir).stage(event, JSON.toJSONString(event), LocalDateTime.now()));
        transactional(new UsageProjectionService(session.getMapper(TokenUsageHourlyAggMapper.class))).rebuild(bucket, bucket.plusHours(1));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_token_usage WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_token_usage_outbox WHERE user_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM t_token_usage_hourly_agg WHERE user_id=1"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM t_token_usage_hourly_agg WHERE user_id=2"));
    }

    @Test
    void creationHoldingUserLockCompletesBeforeClosureAndIsThenCleaned() throws Exception {
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> creation = executor.submit(() -> new TransactionTemplate(manager).executeWithoutResult(ignored -> {
                assertEquals(1L, keys.lockActiveKeyOwner(1L)); locked.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
                jdbc.update("INSERT INTO t_api_key(api_key_id,user_id,tenant_id,api_key,key_prefix) VALUES(104,1,20,'new-key','sk_new')");
            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            Future<?> closure = executor.submit(this::close);
            release.countDown(); creation.get(5, TimeUnit.SECONDS); closure.get(5, TimeUnit.SECONDS);
            assertNull(keys.lockActiveKeyOwner(1L));
            assertNull(session.getMapper(UserTenantMapper.class).lockActiveJoiningUser(1L));
            handler.onEvent(UserClosedEvent.initial(1L));
            assertEquals(0, scalar("SELECT COUNT(*) FROM t_api_key WHERE user_id=1 AND status<>0"));
        } finally { release.countDown(); executor.shutdownNow(); }
    }
}
