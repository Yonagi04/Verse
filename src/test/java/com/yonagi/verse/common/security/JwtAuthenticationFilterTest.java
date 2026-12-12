package com.yonagi.verse.common.security;

import com.yonagi.verse.modules.identity.service.LoginSessionValidationService;
import com.yonagi.verse.modules.budget.infra.adapter.CostReconciliationScopedSessionAuthAdapter;
import com.yonagi.verse.modules.budget.service.CostReconciliationSessionService;
import com.yonagi.verse.modules.identity.service.AccountAvailabilityService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.atomic.AtomicReference;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class JwtAuthenticationFilterTest {

    @Test
    void asyncDispatchStillRunsJwtAuthentication() {
        Fixture fixture = fixture(TenantContextPort.ActiveTenant.EMPTY);
        MockHttpServletRequest request = request();
        request.setDispatcherType(DispatcherType.ASYNC);
        AtomicReference<UserContext> captured = new AtomicReference<>();
        assertDoesNotThrow(() -> fixture.filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> captured.set(UserContextHolder.get())));
        assertNotNull(captured.get());
        assertEquals(10L, captured.get().getUserId());
    }

    @Test
    void downstreamArgumentErrorDoesNotInvalidateToken() {
        Fixture fixture = fixture(state(20L, "MEMBER"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThrows(IllegalArgumentException.class, () -> fixture.filter.doFilterInternal(
                request(), response, (req, res) -> { throw new IllegalArgumentException("业务参数错误"); }));
        assertEquals(200, response.getStatus());
        assertNull(UserContextHolder.get());
    }

    @Test
    void rerankUsesApiKeyAuthentication() {
        Fixture fixture = fixture(TenantContextPort.ActiveTenant.EMPTY);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/rerank");
        request.setServletPath("/api/v1/rerank");
        assertTrue(fixture.filter.shouldNotFilter(request));
    }

    @Test
    void authenticatedUserWithoutTenantKeepsLoginButReceivesNoTenantAuthorities() throws Exception {
        Fixture fixture = fixture(TenantContextPort.ActiveTenant.EMPTY);
        AtomicReference<UserContext> captured = new AtomicReference<>();
        FilterChain chain = (request, response) -> {
            captured.set((UserContext) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
            assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities().isEmpty());
        };

        fixture.filter.doFilterInternal(request(), new MockHttpServletResponse(), chain);

        assertEquals(10L, captured.get().getUserId());
        assertNull(captured.get().getCurrentTenantId());
        assertNull(captured.get().getRole());
    }

    @Test
    void sameTokenUsesLatestDatabaseTenantOnEveryRequest() throws Exception {
        TenantContextPort stateService = mock(TenantContextPort.class);
        when(stateService.resolveActiveTenant(10L))
                .thenReturn(state(20L, "MEMBER"), state(30L, "ADMIN"));
        Fixture fixture = fixture(stateService);
        AtomicReference<Long> seen = new AtomicReference<>();
        FilterChain chain = (request, response) -> seen.set(UserContextHolder.get().getCurrentTenantId());

        fixture.filter.doFilterInternal(request(), new MockHttpServletResponse(), chain);
        assertEquals(20L, seen.get());
        fixture.filter.doFilterInternal(request(), new MockHttpServletResponse(), chain);
        assertEquals(30L, seen.get());
        verify(stateService, times(2)).resolveActiveTenant(10L);
    }

    private static Fixture fixture(TenantContextPort.ActiveTenant state) {
        TenantContextPort service = mock(TenantContextPort.class);
        when(service.resolveActiveTenant(10L)).thenReturn(state);
        return fixture(service);
    }

    @SuppressWarnings("unchecked")
    private static Fixture fixture(TenantContextPort stateService) {
        JwtUtil jwtUtil = mock(JwtUtil.class);
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn("10");
        when(claims.get("username", String.class)).thenReturn("yonagi");
        when(claims.getId()).thenReturn("session-id");
        when(claims.getExpiration()).thenReturn(new Date(System.currentTimeMillis() + 60_000));
        when(jwtUtil.parseToken("token")).thenReturn(claims);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> operations = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(operations);
        when(operations.get(anyString())).thenReturn("10");
        AccountAvailabilityService accounts = mock(AccountAvailabilityService.class);
        when(accounts.isAccountActive(10L)).thenReturn(true);
        return new Fixture(new JwtAuthenticationFilter(new LoginSessionValidationService(jwtUtil, redis, accounts),
                stateService, new CostReconciliationScopedSessionAuthAdapter(mock(CostReconciliationSessionService.class))));
    }

    private static TenantContextPort.ActiveTenant state(Long tenantId, String role) {
        return new TenantContextPort.ActiveTenant(tenantId, role);
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/tenants");
        request.addHeader("Authorization", "Bearer token");
        return request;
    }

    private record Fixture(JwtAuthenticationFilter filter) {
    }
}
