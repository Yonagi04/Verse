package com.yonagi.verse.modules.llm.infra.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LlmUpstreamPropertiesTest {

    @Test
    void defaultsPassValidation() {
        LlmUpstreamProperties properties = new LlmUpstreamProperties();
        assertDoesNotThrow(properties::validate);
    }

    @Test
    void rejectsNonPositiveTimeoutsAndInvalidPoolBounds() {
        LlmUpstreamProperties zeroConnect = new LlmUpstreamProperties();
        zeroConnect.setConnectTimeout(0);
        assertThrows(IllegalArgumentException.class, zeroConnect::validate);

        LlmUpstreamProperties negativeRetries = new LlmUpstreamProperties();
        negativeRetries.setMaxRetries(-1);
        assertThrows(IllegalArgumentException.class, negativeRetries::validate);

        LlmUpstreamProperties routeExceedsTotal = new LlmUpstreamProperties();
        routeExceedsTotal.setMaxConnections(16);
        routeExceedsTotal.setMaxConnectionsPerRoute(32);
        assertThrows(IllegalArgumentException.class, routeExceedsTotal::validate);
    }
}
