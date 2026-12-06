package com.yonagi.verse.modules.identity.web;

import com.yonagi.verse.modules.identity.web.dto.ExternalAttachReqDTO;
import com.yonagi.verse.modules.identity.web.dto.ExternalCompleteReqDTO;
import com.yonagi.verse.modules.identity.web.dto.ExternalFlowStartReqDTO;
import com.yonagi.verse.modules.identity.web.dto.UserRegisterReqDTO;
import com.yonagi.verse.common.convention.result.*;
import com.yonagi.verse.common.security.CurrentUser;
import com.yonagi.verse.modules.identity.web.dto.ExternalAuthRespDTO.*;
import com.yonagi.verse.modules.identity.service.ExternalAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/auth/external")
public class ExternalAuthController {
    private final ExternalAuthService service;
    private final ExternalAuthResponse authResponse;

    @GetMapping("/providers")
    public Result<List<ProviderInfo>> providers() { return Results.success(service.providers()); }
    @PostMapping("/flows")
    public Result<Start> start(@Valid @RequestBody ExternalFlowStartReqDTO input,
                               HttpServletRequest request, HttpServletResponse response) {
        return Results.success(service.start(input, null, authResponse.request(request), authResponse.cookies(response)));
    }
    @GetMapping("/callback/{provider}")
    public ResponseEntity<Void> callback(@PathVariable String provider, HttpServletRequest request,
                                         HttpServletResponse response) {
        return authResponse.redirect(response, () -> service.callback(provider, authResponse.request(request), authResponse.cookies(response)));
    }
    @GetMapping("/flows/{id}")
    public Result<Context> context(@PathVariable String id, HttpServletRequest request) {
        return Results.success(service.context(id, authResponse.request(request)));
    }
    @PostMapping("/flows/{id}/complete")
    public Result<LoginCompletion> complete(@PathVariable String id, @Valid @RequestBody ExternalCompleteReqDTO input, HttpServletRequest request) {
        return Results.success(service.complete(id, input, authResponse.request(request)));
    }
    @PostMapping("/flows/{id}/register")
    public Result<LoginCompletion> register(@PathVariable String id, @Valid @RequestBody UserRegisterReqDTO input, HttpServletRequest request) {
        return Results.success(service.register(id, input, authResponse.request(request)));
    }
    @PostMapping("/flows/{id}/continue-binding")
    public Result<Context> continueBinding(@PathVariable String id, HttpServletRequest request) {
        return Results.success(service.continueBinding(id, authResponse.request(request)));
    }
    @PostMapping("/flows/{id}/attach-current-user")
    public Result<Context> attach(@PathVariable String id, @CurrentUser Long user, @Valid @RequestBody ExternalAttachReqDTO input, HttpServletRequest request) {
        return Results.success(service.attach(id, user, input, authResponse.request(request)));
    }
    @PostMapping("/flows/{id}/cancel")
    public Result<Void> cancel(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        service.cancel(id, authResponse.request(request), authResponse.cookies(response), false);
        return Results.success();
    }
    @PostMapping("/flows/{id}/acknowledge")
    public Result<Void> acknowledge(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        service.cancel(id, authResponse.request(request), authResponse.cookies(response), true);
        return Results.success();
    }
}
