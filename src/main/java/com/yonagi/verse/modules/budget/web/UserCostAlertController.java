package com.yonagi.verse.modules.budget.web;

import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertSettingsService;
import com.yonagi.verse.modules.budget.service.useralert.UserCostAlertQueryService;
import com.yonagi.verse.common.convention.result.*;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.budget.domain.UserCostAlertErrorCode;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsReplaceReqDTO;
import com.yonagi.verse.modules.budget.web.dto.UserCostAlertSettingsRespDTO;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 用户费用预警设置与周期进度入口。 */
@RestController @RequiredArgsConstructor
@RequestMapping("/api/v1/users/me/cost-alert")
public class UserCostAlertController {
    private final UserCostAlertQueryService query;
    private final UserCostAlertSettingsService settings;
    @GetMapping
    public Result<UserCostAlertSettingsRespDTO> getSettings(@CurrentUser Long userId,HttpServletRequest request) {
        validateQuery(request);
        return Results.success(query.getSettings(userId));
    }
    @PutMapping
    public Result<UserCostAlertSettingsRespDTO> replaceSettings(@CurrentUser Long userId,@Valid @RequestBody UserCostAlertSettingsReplaceReqDTO body,
            HttpServletRequest request) {
        validateQuery(request);
        return Results.success(settings.replace(userId,body));
    }
    private void validateQuery(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) {
            throw new ClientException(UserCostAlertErrorCode.INVALID_SETTINGS);
        }
    }
}
