package com.yonagi.verse.modules.usage.web.openapi;

import com.yonagi.verse.common.convention.result.Result;
import com.yonagi.verse.common.convention.result.Results;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.common.security.OpenApiAccess;
import com.yonagi.verse.common.security.OpenApiEndpoint;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.common.security.OpenApiTenantScopeMode;
import com.yonagi.verse.modules.usage.service.UserModelActivityCalendarQueryService;
import com.yonagi.verse.modules.usage.web.dto.UserModelActivityCalendarRespDTO;
import com.yonagi.verse.modules.usage.web.openapi.dto.OpenApiUserActivityCalendarRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 开放平台本人模型成功调用活动日历控制器（第三阶段接口 #2；独立于租户用量报表开关）。
 */
@OpenApiEndpoint
@RestController
@RequestMapping("/openapi/v1/users/me")
@RequiredArgsConstructor
public class UserActivityOpenApiController {

    private final UserModelActivityCalendarQueryService calendarQueryService;

    /** 查询本人最近 365 天或指定自然年的模型成功调用活动日历（租户受限密钥禁止访问）。 */
    @OpenApiAccess(scope = OpenApiScopeEnum.USAGE_READ, tenantScope = OpenApiTenantScopeMode.ACCOUNT_UNSCOPED)
    @GetMapping("/activity-calendar")
    public Result<OpenApiUserActivityCalendarRespDTO> getActivityCalendar(
            @CurrentUser Long userId,
            @RequestParam(required = false, defaultValue = "ROLLING_365") String view,
            @RequestParam(required = false) Integer year) {
        UserModelActivityCalendarRespDTO raw = calendarQueryService.getCalendar(userId, view, year);
        return Results.success(OpenApiUserActivityCalendarRespDTO.from(raw));
    }
}
