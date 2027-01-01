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
    @ValueSource(strings = {"auto", "AUTO", "  Auto  ", "auto:cost", "AUTO:QUALITY", "auto:coding", "auto:unknown"})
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
            "auto,auto,,DEFAULT_AUTO",
            "AUTO:BALANCED,auto:balanced,BALANCED,BUILTIN_STRATEGY",
            "auto:cost,auto:cost,COST_FIRST,BUILTIN_STRATEGY",
            "Auto:Quality,auto:quality,QUALITY_FIRST,BUILTIN_STRATEGY",
            "auto:speed,auto:speed,LATENCY_FIRST,BUILTIN_STRATEGY",
            "AUTO:Coding_Pro-1,auto:coding_pro-1,,CUSTOM_GROUP"
    })
    void resolvesSupportedBuiltinAndCustomAliases(String raw, String expectedAlias,
                                                  String expectedStrategy, String expectedKind) {
        RouteAliasResolver.ResolvedRouteRequest resolved = RouteAliasResolver.resolve(raw, RouteRequestOptions.EMPTY);
        assertEquals(expectedAlias, resolved.normalizedAlias());
        assertEquals(RouteAliasResolver.AliasKind.valueOf(expectedKind), resolved.aliasKind());
        if (expectedStrategy == null || expectedStrategy.isBlank()) {
            assertNull(resolved.explicitStrategy());
        } else {
            assertEquals(RouteStrategy.valueOf(expectedStrategy), resolved.explicitStrategy());
        }
        assertNull(resolved.sessionId());
    }

    @Test
    void strategyHeaderOverridesBuiltinOrCustomAliasAndIsolatesStickyGroupKey() {
        RouteRequestOptions options = RouteRequestOptions.of(" quality_first ", " sess_2026:user-1.a ");
        RouteAliasResolver.ResolvedRouteRequest builtin = RouteAliasResolver.resolve("auto:cost", options);
        assertEquals("auto:cost", builtin.normalizedAlias());
        assertEquals(RouteStrategy.QUALITY_FIRST, builtin.explicitStrategy());
        assertEquals("sess_2026:user-1.a", builtin.sessionId());
        assertEquals("default", builtin.stickyGroupKey());

        RouteAliasResolver.ResolvedRouteRequest custom = RouteAliasResolver.resolve("auto:coding", options);
        assertEquals("auto:coding", custom.normalizedAlias());
        assertTrue(custom.isCustomGroup());
        assertEquals(RouteStrategy.QUALITY_FIRST, custom.explicitStrategy());
        assertEquals("coding", custom.stickyGroupKey());
    }

    @Test
    void validatesCustomRouteGroupSlugsAndRejectsReservedWordsOrMalformedAliases() {
        assertEquals("auto:coding", RouteAliasResolver.normalizeCustomAliasOrNull("coding"));
        assertEquals("auto:support_cn-1", RouteAliasResolver.normalizeCustomAliasOrNull("  AUTO:Support_CN-1 "));

        for (String reserved : new String[]{"balanced", "cost", "quality", "speed", "default", "system"}) {
            assertNull(RouteAliasResolver.normalizeCustomAliasOrNull(reserved));
            assertNull(RouteAliasResolver.normalizeCustomAliasOrNull("auto:" + reserved));
        }

        for (String malformed : new String[]{"a", "-bad", "_bad", "bad space", "bad:colon", "a".repeat(33)}) {
            assertNull(RouteAliasResolver.normalizeCustomAliasOrNull(malformed));
            ClientException ex = assertThrows(ClientException.class,
                    () -> RouteAliasResolver.resolve("auto:" + malformed, RouteRequestOptions.EMPTY));
            assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), ex.getErrorCode());
        }

        ClientException reservedDefault = assertThrows(ClientException.class,
                () -> RouteAliasResolver.resolve("auto:default", RouteRequestOptions.EMPTY));
        assertEquals(LlmForwardErrorCodeEnum.ROUTE_PARAM_INVALID.code(), reservedDefault.getErrorCode());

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
