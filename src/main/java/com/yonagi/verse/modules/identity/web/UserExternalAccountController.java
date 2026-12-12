package com.yonagi.verse.modules.identity.web;

import com.yonagi.verse.modules.identity.web.dto.ExternalFlowStartReqDTO;
import com.yonagi.verse.modules.identity.web.dto.ExternalReauthReqDTO;
import com.yonagi.verse.modules.identity.web.dto.ExternalUnbindReqDTO;
import com.yonagi.verse.common.convention.result.*;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.identity.web.dto.ExternalAuthRespDTO.*;
import com.yonagi.verse.modules.identity.service.ExternalAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/users/me/external-accounts")
public class UserExternalAccountController {
    private final ExternalAuthService service;
    private final ExternalAuthResponse authResponse;

    @GetMapping
    public Result<List<BindingInfo>> list(@CurrentUser Long user, HttpServletRequest request) {
        return Results.success(service.list(user, authResponse.request(request)));
    }
    @PostMapping("/reauth")
    public Result<Reauth> reauth(@CurrentUser Long user, @Valid @RequestBody ExternalReauthReqDTO input, HttpServletRequest request) {
        return Results.success(service.reauth(user, input, authResponse.request(request)));
    }
    @PostMapping("/flows")
    public Result<Start> start(@CurrentUser Long user, @Valid @RequestBody ExternalFlowStartReqDTO input,
                               HttpServletRequest request, HttpServletResponse response) {
        return Results.success(service.start(input, user, authResponse.request(request), authResponse.cookies(response)));
    }
    @PostMapping("/flows/{id}/confirm")
    public Result<BindingResult> confirm(@CurrentUser Long user, @PathVariable String id, HttpServletRequest request) {
        return Results.success(service.confirm(id, user, authResponse.request(request)));
    }
    @PostMapping("/{bindingId}/unbind")
    public Result<BindingResult> unbind(@CurrentUser Long user, @PathVariable String bindingId, @Valid @RequestBody ExternalUnbindReqDTO input, HttpServletRequest request) {
        if (!bindingId.matches("[0-9]{1,19}")) throw new com.yonagi.verse.common.convention.exception.ClientException(com.yonagi.verse.modules.identity.domain.ExternalAuthErrorCodeEnum.ACTION_NOT_ALLOWED);
        return Results.success(service.unbind(user, bindingId, input, authResponse.request(request)));
    }
}
