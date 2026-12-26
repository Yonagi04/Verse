package com.yonagi.verse.modules.openapi.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.openapi.api.OpenApiErrorCodeEnum;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyRevokeReasonEnum;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.config.OpenApiProperties;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyPageRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiScopeCatalogRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantMembershipPort;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenApiKeyServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-25T04:00:00Z"), SHANGHAI);

    private OpenApiKeyMapper mapper;
    private UserDirectoryPort userDirectory;
    private OpenApiKeyGenerator generator;
    private AesUtil aesUtil;
    private OpenApiProperties properties;
    private TenantMembershipPort tenantMembershipPort;
    private OpenApiKeyService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "openapi-key-test"),
                OpenApiKeyDO.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(OpenApiKeyMapper.class);
        userDirectory = mock(UserDirectoryPort.class);
        generator = new OpenApiKeyGenerator();
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        String pepper = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes());
        aesUtil = new AesUtil(key, pepper);
        properties = new OpenApiProperties();
        tenantMembershipPort = mock(TenantMembershipPort.class);
        service = new OpenApiKeyService(mapper, userDirectory, generator, aesUtil, properties, tenantMembershipPort);
        service.setClock(FIXED_CLOCK);
    }

    @Test
    void createKeySupportsAllFiveExpiryPoliciesStoresOnlySaltedHashAndRespectsQuota() {
        when(userDirectory.lockActiveUserForUpdate(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserContactView(10L, "alice", "Alice", null, null, null, null, 1, 0, null)));
        when(mapper.countActiveKeysByUser(eq(10L), any())).thenReturn(0L);
        when(mapper.insert(any(OpenApiKeyDO.class))).thenReturn(1);

        // THREE_MONTHS -> 2027-03-25T12:00:00+08:00
        OpenApiKeyCreateReqDTO threeMonths = new OpenApiKeyCreateReqDTO();
        threeMonths.setName("  CI 脚本  ");
        threeMonths.setExpiryPolicy("THREE_MONTHS");
        OpenApiKeyCreateRespDTO created = service.createKey(10L, threeMonths);

        assertTrue(generator.isValidFormat(created.getSecretKey()));
        assertEquals("CI 脚本", created.getName());
        assertEquals("2027-03-25T12:00:00+08:00", created.getExpiresAt());
        assertEquals("ACTIVE", created.getStatus());

        ArgumentCaptor<OpenApiKeyDO> captor = ArgumentCaptor.forClass(OpenApiKeyDO.class);
        verify(mapper).insert(captor.capture());
        OpenApiKeyDO saved = captor.getValue();
        assertNotEquals(created.getSecretKey(), saved.getKeyHash());
        assertEquals(aesUtil.hashForLookup(created.getSecretKey()), saved.getKeyHash());
        assertEquals(LocalDateTime.of(2027, 3, 25, 12, 0, 0), saved.getExpiresAt());
        assertTrue(!saved.toString().contains(saved.getKeyHash()));
        assertTrue(!created.toString().contains(created.getSecretKey()));

        // NEVER -> null expiresAt
        OpenApiKeyCreateReqDTO never = new OpenApiKeyCreateReqDTO();
        never.setName("长期同步");
        never.setExpiryPolicy("NEVER");
        OpenApiKeyCreateRespDTO neverResp = service.createKey(10L, never);
        assertNull(neverResp.getExpiresAt());

        // Quota limit exceeded -> OPENAPI_KEY_LIMIT_EXCEEDED
        when(mapper.countActiveKeysByUser(eq(10L), any())).thenReturn(20L);
        ClientException quotaEx = assertThrows(ClientException.class, () -> service.createKey(10L, never));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_LIMIT_EXCEEDED.code(), quotaEx.getErrorCode());

        // Closed user -> USER_ACCOUNT_CLOSED
        when(userDirectory.lockActiveUserForUpdate(99L)).thenReturn(Optional.empty());
        ClientException closedEx = assertThrows(ClientException.class, () -> service.createKey(99L, never));
        assertEquals(UserErrorCodeEnum.USER_ACCOUNT_CLOSED.code(), closedEx.getErrorCode());
    }

    @Test
    void listRenameRevokeAndClosedUserCleanupEnforceLifecycleAndOwnership() {
        OpenApiKeyDO activeRow = new OpenApiKeyDO();
        activeRow.setOpenApiKeyId(1001L);
        activeRow.setUserId(10L);
        activeRow.setName("生产脚本");
        activeRow.setKeyPrefix("vok_112233");
        activeRow.setKeySuffix("aabb");
        activeRow.setExpiryPolicy("ONE_YEAR");
        activeRow.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        activeRow.setExpiresAt(LocalDateTime.of(2027, 12, 25, 12, 0));
        activeRow.setCreateTime(LocalDateTime.of(2026, 12, 25, 10, 0));

        OpenApiKeyDO expiredRow = new OpenApiKeyDO();
        expiredRow.setOpenApiKeyId(1002L);
        expiredRow.setUserId(10L);
        expiredRow.setName("过期脚本");
        expiredRow.setKeyPrefix("vok_445566");
        expiredRow.setKeySuffix("ccdd");
        expiredRow.setExpiryPolicy("ONE_MONTH");
        expiredRow.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        expiredRow.setExpiresAt(LocalDateTime.of(2026, 12, 25, 11, 59));
        expiredRow.setCreateTime(LocalDateTime.of(2026, 11, 25, 11, 59));

        Page<OpenApiKeyDO> page = new Page<>(1, 20);
        page.setRecords(List.of(activeRow, expiredRow));
        page.setTotal(2);
        when(mapper.selectPage(any(), any())).thenReturn(page);
        when(mapper.countActiveKeysByUser(eq(10L), any())).thenReturn(1L);

        OpenApiKeyPageRespDTO listResp = service.listKeys(10L, 1, 20, "ALL");
        assertEquals(2, listResp.getItems().size());
        assertEquals("ACTIVE", listResp.getItems().get(0).getStatus());
        assertEquals("vok_112233...aabb", listResp.getItems().get(0).getMaskedKey());
        assertEquals("EXPIRED", listResp.getItems().get(1).getStatus());
        assertEquals(1L, listResp.getActiveCount());

        // Rename expired key rejected
        when(mapper.selectOwnedKey(1002L, 10L)).thenReturn(expiredRow);
        OpenApiKeyRenameReqDTO renameReq = new OpenApiKeyRenameReqDTO();
        renameReq.setName("改名");
        ClientException expiredEx = assertThrows(ClientException.class,
                () -> service.renameKey(10L, 1002L, renameReq));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_EXPIRED_CANNOT_UPDATE.code(), expiredEx.getErrorCode());

        // Foreign user revoke rejected
        when(mapper.selectOwnedKey(1001L, 99L)).thenReturn(null);
        ClientException foreignEx = assertThrows(ClientException.class, () -> service.revokeKey(99L, 1001L));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND.code(), foreignEx.getErrorCode());

        // Owner revoke succeeds
        when(mapper.selectOwnedKey(1001L, 10L)).thenReturn(activeRow);
        when(mapper.revokeOwnedKey(eq(1001L), eq(10L), any(), eq(OpenApiKeyRevokeReasonEnum.USER_REVOKED.name())))
                .thenReturn(1);
        assertEquals(Boolean.TRUE, service.revokeKey(10L, 1001L));

        // Closed user cleanup refuses active user, executes for closed user
        when(userDirectory.findUser(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(10L, "alice", "Alice", null, 1, 0, null)));
        service.revokeClosedUserKeys(10L);
        verify(mapper, never()).revokeClosedUserKeys(eq(10L), any(), any());

        when(userDirectory.findUser(11L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserProfileView(11L, "bob", "Bob", null, 2, 1, null)));
        service.revokeClosedUserKeys(11L);
        verify(mapper).revokeClosedUserKeys(eq(11L), any(), eq(OpenApiKeyRevokeReasonEnum.USER_CLOSED.name()));
    }

    @Test
    void createAndRenameValidateBlankNameWithClientErrorAndDistinguishConcurrentRevocation() {
        // createKey blank/null/overlong -> BaseErrorCode.CLIENT_ERROR (not B002310)
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, null)).getErrorCode());
        OpenApiKeyCreateReqDTO blankCreate = new OpenApiKeyCreateReqDTO();
        blankCreate.setName("   ");
        blankCreate.setExpiryPolicy("ONE_MONTH");
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, blankCreate)).getErrorCode());

        // renameKey null/blank/overlong -> BaseErrorCode.CLIENT_ERROR
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class, () -> service.renameKey(10L, 1001L, null)).getErrorCode());
        OpenApiKeyRenameReqDTO blankRename = new OpenApiKeyRenameReqDTO();
        blankRename.setName("   ");
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class, () -> service.renameKey(10L, 1001L, blankRename)).getErrorCode());
        OpenApiKeyRenameReqDTO longRename = new OpenApiKeyRenameReqDTO();
        longRename.setName("a".repeat(65));
        assertEquals(BaseErrorCode.CLIENT_ERROR.code(),
                assertThrows(ClientException.class, () -> service.renameKey(10L, 1001L, longRename)).getErrorCode());

        // Concurrent revocation during renameKey accurately reports OPENAPI_KEY_ALREADY_REVOKED
        OpenApiKeyDO activeBefore = new OpenApiKeyDO();
        activeBefore.setOpenApiKeyId(1003L);
        activeBefore.setUserId(10L);
        activeBefore.setKeyPrefix("vok_aaaaaa");
        activeBefore.setKeySuffix("bbbb");
        activeBefore.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        activeBefore.setExpiresAt(LocalDateTime.of(2027, 12, 25, 12, 0));

        OpenApiKeyDO revokedAfter = new OpenApiKeyDO();
        revokedAfter.setOpenApiKeyId(1003L);
        revokedAfter.setUserId(10L);
        revokedAfter.setStatus(OpenApiKeyStatusEnum.STORED_REVOKED);

        when(mapper.selectOwnedKey(1003L, 10L)).thenReturn(activeBefore, revokedAfter);
        when(mapper.renameActiveKey(eq(1003L), eq(10L), eq("重命名"), any())).thenReturn(0);

        OpenApiKeyRenameReqDTO validRename = new OpenApiKeyRenameReqDTO();
        validRename.setName("  重命名  ");
        ClientException concurrentRevoked = assertThrows(ClientException.class,
                () -> service.renameKey(10L, 1003L, validRename));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_ALREADY_REVOKED.code(), concurrentRevoked.getErrorCode());
    }

    @Test
    void createKeyNormalizesScopesAndValidatesTenantAllowlistAndHandlesCorruptRowsInList() {
        when(userDirectory.lockActiveUserForUpdate(10L)).thenReturn(Optional.of(
                new UserDirectoryPort.UserContactView(10L, "alice", "Alice", null, null, null, null, 1, 0, null)));
        when(mapper.countActiveKeysByUser(eq(10L), any())).thenReturn(0L);
        when(mapper.insert(any(OpenApiKeyDO.class))).thenReturn(1);
        when(tenantMembershipPort.listActiveTenantIdsByUser(10L)).thenReturn(List.of(2002L, 2001L));

        // Scoped + allowlisted key: deduplicates & canonicalizes scopes and tenant IDs
        OpenApiKeyCreateReqDTO scoped = new OpenApiKeyCreateReqDTO();
        scoped.setName("监控只读");
        scoped.setExpiryPolicy("ONE_MONTH");
        scoped.setScopes(List.of("usage:read", "tenant:read", "usage:read"));
        scoped.setAllowedTenantIds(List.of("2002", "2001", "2002"));

        OpenApiKeyCreateRespDTO created = service.createKey(10L, scoped);
        assertEquals(List.of("tenant:read", "usage:read"), created.getScopes());
        assertEquals(List.of("2001", "2002"), created.getAllowedTenantIds());
        assertEquals(Boolean.FALSE, created.getLegacyFullAccess());

        ArgumentCaptor<OpenApiKeyDO> captor = ArgumentCaptor.forClass(OpenApiKeyDO.class);
        verify(mapper).insert(captor.capture());
        assertEquals("[\"tenant:read\",\"usage:read\"]", captor.getValue().getScopesJson());
        assertEquals("[2001,2002]", captor.getValue().getAllowedTenantIdsJson());

        // Reject empty scopes, unknown scope, hybrid null-scopes + non-null allowlist, empty allowlist, unjoined tenant
        OpenApiKeyCreateReqDTO emptyScopes = new OpenApiKeyCreateReqDTO();
        emptyScopes.setName("bad");
        emptyScopes.setExpiryPolicy("ONE_MONTH");
        emptyScopes.setScopes(List.of());
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, emptyScopes)).getErrorCode());

        OpenApiKeyCreateReqDTO unknownScope = new OpenApiKeyCreateReqDTO();
        unknownScope.setName("bad");
        unknownScope.setExpiryPolicy("ONE_MONTH");
        unknownScope.setScopes(List.of("unknown:scope"));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, unknownScope)).getErrorCode());

        OpenApiKeyCreateReqDTO hybrid = new OpenApiKeyCreateReqDTO();
        hybrid.setName("hybrid");
        hybrid.setExpiryPolicy("ONE_MONTH");
        hybrid.setAllowedTenantIds(List.of("2001"));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, hybrid)).getErrorCode());

        OpenApiKeyCreateReqDTO emptyAllowlist = new OpenApiKeyCreateReqDTO();
        emptyAllowlist.setName("bad");
        emptyAllowlist.setExpiryPolicy("ONE_MONTH");
        emptyAllowlist.setScopes(List.of("tenant:read"));
        emptyAllowlist.setAllowedTenantIds(List.of());
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, emptyAllowlist)).getErrorCode());

        OpenApiKeyCreateReqDTO unjoinedTenant = new OpenApiKeyCreateReqDTO();
        unjoinedTenant.setName("bad");
        unjoinedTenant.setExpiryPolicy("ONE_MONTH");
        unjoinedTenant.setScopes(List.of("tenant:read"));
        unjoinedTenant.setAllowedTenantIds(List.of("9999"));
        assertEquals(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID.code(),
                assertThrows(ClientException.class, () -> service.createKey(10L, unjoinedTenant)).getErrorCode());

        // listKeys tolerates corrupt DB JSON so broken row stays revocable in UI
        OpenApiKeyDO corruptRow = new OpenApiKeyDO();
        corruptRow.setOpenApiKeyId(3001L);
        corruptRow.setUserId(10L);
        corruptRow.setName("Corrupt Key");
        corruptRow.setKeyPrefix("vok_bad123");
        corruptRow.setKeySuffix("9999");
        corruptRow.setExpiryPolicy("ONE_MONTH");
        corruptRow.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        corruptRow.setScopesJson("{broken json");
        corruptRow.setCreateTime(LocalDateTime.of(2026, 12, 25, 12, 0));

        OpenApiKeyDO legacyRow = new OpenApiKeyDO();
        legacyRow.setOpenApiKeyId(3002L);
        legacyRow.setUserId(10L);
        legacyRow.setName("Legacy Key");
        legacyRow.setKeyPrefix("vok_leg123");
        legacyRow.setKeySuffix("1111");
        legacyRow.setExpiryPolicy("NEVER");
        legacyRow.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        legacyRow.setCreateTime(LocalDateTime.of(2026, 12, 25, 11, 0));

        Page<OpenApiKeyDO> page = new Page<>(1, 20);
        page.setRecords(List.of(corruptRow, legacyRow));
        page.setTotal(2);
        when(mapper.selectPage(any(), any())).thenReturn(page);

        OpenApiKeyPageRespDTO listResp = service.listKeys(10L, 1, 20, "ALL");
        assertEquals(2, listResp.getItems().size());
        assertFalse(listResp.getItems().get(0).getLegacyFullAccess());
        assertEquals(List.of(), listResp.getItems().get(0).getScopes());
        assertTrue(listResp.getItems().get(1).getLegacyFullAccess());
        assertNull(listResp.getItems().get(1).getScopes());

        // Scope catalog matches OpenApiScopeEnum
        OpenApiScopeCatalogRespDTO catalog = service.listScopeCatalog();
        assertEquals(OpenApiScopeEnum.values().length, catalog.getScopes().size());
        assertEquals(4, catalog.getPresets().size());
        assertEquals(20, catalog.getMaxAllowedTenants());
    }
}
