package com.yonagi.verse.modules.notification.web.openapi;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.async.api.DomainEventPublisher;
import com.yonagi.verse.common.cache.QueryCache;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.notification.domain.NotificationErrorCodeEnum;
import com.yonagi.verse.modules.notification.infra.entity.NotificationDO;
import com.yonagi.verse.modules.notification.infra.entity.NotificationRecipientDO;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationMapper;
import com.yonagi.verse.modules.notification.infra.mapper.NotificationRecipientMapper;
import com.yonagi.verse.modules.notification.service.NotificationCreationService;
import com.yonagi.verse.modules.notification.service.NotificationService;
import com.yonagi.verse.modules.notification.web.dto.NotificationListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationRecentListRespDTO;
import com.yonagi.verse.modules.notification.web.dto.NotificationUnreadCountRespDTO;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.web.openapi.TenantOpenApiErrorStatusContributor;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NotificationOpenApiTest {

    private NotificationService mockService;
    private MockMvc mvc;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(
                new MybatisConfiguration(), "notification-openapi-test");
        TableInfoHelper.initTableInfo(assistant, NotificationRecipientDO.class);
        TableInfoHelper.initTableInfo(assistant, NotificationDO.class);
    }

    @BeforeEach
    void setUp() {
        mockService = mock(NotificationService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(List.of(
                new NotificationOpenApiErrorStatusContributor(),
                new TenantOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new NotificationOpenApiController(mockService))
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver())
                .setControllerAdvice(new OpenApiExceptionHandler(statusMapper), new OpenApiResponseAdvice())
                .build();
        UserContextHolder.set(new UserContext().setUserId(42L).setUsername("alice"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceReadOnlyNeverMutatesIsReadAndMarkReadIsIdempotent() {
        NotificationMapper notificationMapper = mock(NotificationMapper.class);
        NotificationRecipientMapper recipientMapper = mock(NotificationRecipientMapper.class);
        QueryCache queryCache = mock(QueryCache.class);
        NotificationService realService = new NotificationService(
                notificationMapper,
                mock(TenantAccessPort.class),
                recipientMapper,
                mock(DomainEventPublisher.class),
                queryCache,
                mock(NotificationCreationService.class));

        Date createdAt = Date.from(Instant.parse("2026-12-25T04:00:00Z"));
        NotificationRecipientDO unreadRecipient = new NotificationRecipientDO(1L, 42L, 7001L, 0, null, createdAt);
        when(recipientMapper.selectOne(any())).thenReturn(unreadRecipient);

        NotificationDO content = new NotificationDO();
        content.setNotificationId(7001L);
        content.setType("SYSTEM");
        content.setSeverity("WARNING");
        content.setTitle("成本预警");
        content.setContent("租户成本已达 80%");
        when(queryCache.read(eq("notification-content"), anyString(), eq(7001L), eq(NotificationDO.class),
                anyList(), anyLong(), any(Supplier.class))).thenReturn(content);

        // Pure read-only: NEVER updates recipientMapper
        NotificationService.ReadOnlyNotificationDetail detail = realService.getNotificationReadOnly(42L, 7001L);
        assertEquals(7001L, detail.notificationId());
        assertFalse(detail.read());
        verify(recipientMapper, never()).update(any());

        // Explicit markNotificationRead executes conditional update
        when(recipientMapper.update(any())).thenReturn(1);
        realService.markNotificationRead(42L, 7001L);
        verify(recipientMapper).update(any());

        // Already read -> idempotent no-op without extra update
        NotificationRecipientDO alreadyRead = new NotificationRecipientDO(1L, 42L, 7001L, 1, createdAt, createdAt);
        when(recipientMapper.selectOne(any())).thenReturn(alreadyRead);
        realService.markNotificationRead(42L, 7001L);
        verify(recipientMapper).update(any()); // still 1

        // Cross-user / not found -> 404 NOTIFICATION_NOT_FOUND
        when(recipientMapper.selectOne(any())).thenReturn(null);
        ClientException notFound = assertThrows(ClientException.class,
                () -> realService.markNotificationRead(42L, 9999L));
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(), notFound.getErrorCode());

        // Read-only null id, missing recipient, missing content -> 404 NOTIFICATION_NOT_FOUND
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realService.getNotificationReadOnly(42L, null)).getErrorCode());
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realService.getNotificationReadOnly(42L, 9999L)).getErrorCode());
        when(recipientMapper.selectOne(any())).thenReturn(unreadRecipient);
        when(queryCache.read(eq("notification-content"), anyString(), eq(7001L), eq(NotificationDO.class),
                anyList(), anyLong(), any(Supplier.class))).thenReturn(null);
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realService.getNotificationReadOnly(42L, 7001L)).getErrorCode());

        // markNotificationRead null id & negative update count -> NOTIFICATION_READ_FAILED
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code(),
                assertThrows(ClientException.class,
                        () -> realService.markNotificationRead(42L, null)).getErrorCode());
        when(recipientMapper.update(any())).thenReturn(-1);
        assertEquals(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED.code(),
                assertThrows(ClientException.class,
                        () -> realService.markNotificationRead(42L, 7001L)).getErrorCode());
    }

    @Test
    void controllerRejectsInvalidFiltersBeforeTouchingCacheAndNormalizesResponses() throws Exception {
        // Invalid type / severity -> 400 BEFORE hitting @QueryCached service
        mvc.perform(get("/openapi/v1/notifications?type=INVALID"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()));

        mvc.perform(get("/openapi/v1/notifications?severity=CRITICAL_FAKE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(BaseErrorCode.CLIENT_ERROR.code()));

        verifyNoInteractions(mockService);

        Date ts = Date.from(Instant.parse("2026-12-25T04:00:00Z"));
        NotificationListRespDTO listResp = new NotificationListRespDTO()
                .setTotal(1)
                .setRecords(List.of(new NotificationListRespDTO.NotificationInfo()
                        .setNotificationId(7001L)
                        .setTitle("预警")
                        .setContent("达到阈值")
                        .setType("SYSTEM")
                        .setSeverity("WARNING")
                        .setIsRead(Boolean.FALSE)
                        .setCreateTime(ts)));
        when(mockService.getNotificationList(eq(42L), any())).thenReturn(listResp);

        mvc.perform(get("/openapi/v1/notifications?page=1&size=20&type=SYSTEM&severity=WARNING&read=false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.totalPages").value(1))
                .andExpect(jsonPath("$.data.items[0].notificationId").value("7001"))
                .andExpect(jsonPath("$.data.items[0].read").value(false))
                .andExpect(jsonPath("$.data.items[0].createdAt").value("2026-12-25T12:00:00+08:00"));

        when(mockService.getUnreadNotificationCount(42L)).thenReturn(new NotificationUnreadCountRespDTO(3L));
        mvc.perform(get("/openapi/v1/notifications/unread-count"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(3));

        when(mockService.getNotificationReadOnly(42L, 7001L)).thenReturn(
                new NotificationService.ReadOnlyNotificationDetail(
                        7001L, "SYSTEM", "WARNING", "预警", "达到阈值", null, false, null, ts));
        mvc.perform(get("/openapi/v1/notifications/7001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.read").value(false))
                .andExpect(jsonPath("$.data.createdAt").value("2026-12-25T12:00:00+08:00"));

        mvc.perform(post("/openapi/v1/notifications/7001/read"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.notificationId").value("7001"))
                .andExpect(jsonPath("$.data.read").value(true));

        when(mockService.readAllUnreadNotifications(42L)).thenReturn(3);
        mvc.perform(post("/openapi/v1/notifications/read-all"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markedCount").value(3));

        when(mockService.getRecentNotifications(42L, 2001L)).thenReturn(
                new NotificationRecentListRespDTO(List.of(
                        new NotificationRecentListRespDTO.NotificationInfo()
                                .setNotificationId(8001L)
                                .setTitle("维护公告")
                                .setContent("今晚升级")
                                .setSeverity("INFO")
                                .setCreateTime(ts))));
        mvc.perform(get("/openapi/v1/tenants/2001/notifications/recent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].notificationId").value("8001"))
                .andExpect(jsonPath("$.data[0].createdAt").value("2026-12-25T12:00:00+08:00"));

        // Blank type filter rejected; read=true & empty list & null service results handled cleanly
        mvc.perform(get("/openapi/v1/notifications?type=%20%20"))
                .andExpect(status().isBadRequest());
        when(mockService.getNotificationList(eq(42L), any()))
                .thenReturn(new NotificationListRespDTO().setTotal(0).setRecords(null));
        mvc.perform(get("/openapi/v1/notifications?read=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.totalPages").value(0))
                .andExpect(jsonPath("$.data.items").isEmpty());
        when(mockService.getUnreadNotificationCount(42L)).thenReturn(null);
        mvc.perform(get("/openapi/v1/notifications/unread-count"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unreadCount").value(0));
        when(mockService.readAllUnreadNotifications(42L)).thenReturn(null);
        mvc.perform(post("/openapi/v1/notifications/read-all"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markedCount").value(0));
        when(mockService.getRecentNotifications(42L, 2001L)).thenReturn(null);
        mvc.perform(get("/openapi/v1/tenants/2001/notifications/recent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // Error status contributor maps NOTIFICATION_NOT_FOUND -> 404 and NOTIFICATION_READ_FAILED -> 500
        when(mockService.getNotificationReadOnly(42L, 9999L))
                .thenThrow(new ClientException(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND));
        mvc.perform(get("/openapi/v1/notifications/9999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(NotificationErrorCodeEnum.NOTIFICATION_NOT_FOUND.code()));

        doThrow(new ClientException(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED))
                .when(mockService).markNotificationRead(42L, 9998L);
        mvc.perform(post("/openapi/v1/notifications/9998/read"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(NotificationErrorCodeEnum.NOTIFICATION_READ_FAILED.code()));
    }
}
