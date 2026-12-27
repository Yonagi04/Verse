package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouteAliasResolverTest {

    @ParameterizedTest
    @ValueSource(strings = {"auto", "AUTO", "  Auto  ", "auto:cost", "AUTO:QUALITY", "auto:unknown"})
    void identifiesReservedAutoAliasesCaseInsensitively(String alias) {
        assertTrue(RouteAliasResolver.isReservedAlias(alias));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "gpt-4o", "automatic", "my-auto", "claude:auto"})
    void nonReservedModelNamesAreNotMatched(String model) {
        assertFalse(RouteAliasResolver.isReservedAlias(model));
    }

    @Test
    void nullModelIsNotReserved() {
        assertFalse(RouteAliasResolver.isReservedAlias(null));
    }

    @ParameterizedTest
    @CsvSource({
            "auto,auto,",
            "AUTO:BALANCED,auto:balanced,BALANCED",
            "auto:cost,auto:cost,COST_FIRST",
            "Auto:Quality,auto:quality,QUALITY_FIRST",
            "auto:speed,auto:speed,LATENCY_FIRST"
    })
    void resolvesSupportedAliasesAndExplicitStrategy(String raw, String expectedAlias, String expectedStrategy) {
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(raw, RouteRequestOptions.EMPTY);
        assertEquals(expectedAlias, resolved.normalizedAlias());
        if (expectedStrategy == null || expectedStrategy.isBlank()) {
            assertNull(resolved.explicitStrategy());
        } else {
            assertEquals(RouteStrategy.valueOf(expectedStrategy), resolved.explicitStrategy());
        }
        assertNull(resolved.sessionId());
    }

    @Test
    void strategyHeaderOverridesAliasStrategyAndValidatesSessionId() {
        RouteRequestOptions options = RouteRequestOptions.of(" quality_first ", " sess_2026:user-1.a ");
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve("auto:cost", options);
        assertEquals("auto:cost", resolved.normalizedAlias());
        assertEquals(RouteStrategy.QUALITY_FIRST, resolved.explicitStrategy());
        assertEquals("sess_2026:user-1.a", resolved.sessionId());
    }

    @Test
    void rejectsUnknownAutoAliasInvalidHeaderAndInvalidSessionId() {
        ClientException unknownAlias = assertThrows(ClientException.class,
                () -> RouteAliasResolver.resolve("auto:fast", RouteRequestOptions.EMPTY));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), unknownAlias.getErrorCode());

        ClientException badStrategy = assertThrows(ClientException.class,
                () -> RouteAliasResolver.resolve("auto", RouteRequestOptions.of("CHEAPEST", null)));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), badStrategy.getErrorCode());

        ClientException badSession = assertThrows(ClientException.class,
                () -> RouteAliasResolver.resolve("auto", RouteRequestOptions.of(null, "bad session with spaces!")));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), badSession.getErrorCode());

        String overlongSession = "a".repeat(129);
        ClientException longSession = assertThrows(ClientException.class,
                () -> RouteAliasResolver.resolve("auto", RouteRequestOptions.of(null, overlongSession)));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), longSession.getErrorCode());
    }
}
