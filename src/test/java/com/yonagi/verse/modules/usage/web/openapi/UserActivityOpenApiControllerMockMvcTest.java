package com.yonagi.verse.modules.usage.web.openapi;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.CurrentUserArgumentResolver;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.web.OpenApiExceptionHandler;
import com.yonagi.verse.common.web.OpenApiHttpStatusMapper;
import com.yonagi.verse.common.web.OpenApiResponseAdvice;
import com.yonagi.verse.modules.usage.domain.UserModelActivityCalendarErrorCode;
import com.yonagi.verse.modules.usage.service.UserModelActivityCalendarQueryService;
import com.yonagi.verse.modules.usage.web.dto.UserModelActivityCalendarRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UserActivityOpenApiControllerMockMvcTest {

    private UserModelActivityCalendarQueryService calendarQueryService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        calendarQueryService = mock(UserModelActivityCalendarQueryService.class);
        OpenApiHttpStatusMapper statusMapper = new OpenApiHttpStatusMapper(
                List.of(new UsageOpenApiErrorStatusContributor()));
        mvc = MockMvcBuilders.standaloneSetup(new UserActivityOpenApiController(calendarQueryService))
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
    void returnsNormalizedCalendarAndMapsInvalidRangeTo400() throws Exception {
        UserModelActivityCalendarRespDTO raw = new UserModelActivityCalendarRespDTO(
                "ROLLING_365", null, "Asia/Shanghai", "2026-12-26", "2025-12-27", "2026-12-26",
                "128", "READY", "2026-12-26T12:00+08:00", "2026-12-26T11:55:10.123+08:00",
                0L, true,
                List.of(new UserModelActivityCalendarRespDTO.Coverage("2025-12-27", "2026-12-26", "COMPLETE", null)),
                List.of(new UserModelActivityCalendarRespDTO.Day("2026-12-26", "5", "COMPLETE")));
        when(calendarQueryService.getCalendar(42L, "ROLLING_365", null)).thenReturn(raw);

        mvc.perform(get("/openapi/v1/users/me/activity-calendar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.totalSuccessCount").value("128"))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-26T12:00:00+08:00"))
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-26T11:55:10+08:00"));

        when(calendarQueryService.getCalendar(42L, "YEAR", 2019))
                .thenThrow(new ClientException(UserModelActivityCalendarErrorCode.INVALID_RANGE));

        mvc.perform(get("/openapi/v1/users/me/activity-calendar?view=YEAR&year=2019"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(UserModelActivityCalendarErrorCode.INVALID_RANGE.code()));
    }
}
