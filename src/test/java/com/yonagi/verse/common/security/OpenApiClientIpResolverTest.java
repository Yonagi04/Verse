package com.yonagi.verse.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiClientIpResolverTest {

    @Test
    void extractsFirstValidForwardedIpv4AndIpv6() {
        MockHttpServletRequest ipv4 = new MockHttpServletRequest();
        ipv4.addHeader("X-Forwarded-For", "203.0.113.10, 10.0.0.1");
        ipv4.setRemoteAddr("127.0.0.1");
        assertEquals("203.0.113.10", OpenApiClientIpResolver.resolve(ipv4));

        MockHttpServletRequest ipv6 = new MockHttpServletRequest();
        ipv6.addHeader("X-Real-IP", "[2001:db8::1]");
        ipv6.setRemoteAddr("127.0.0.1");
        assertEquals("2001:db8::1", OpenApiClientIpResolver.resolve(ipv6));
    }

    @Test
    void rejectsMalformedOrLogInjectionForwardedHeaderAndFallsBackToRemoteAddr() {
        MockHttpServletRequest injected = new MockHttpServletRequest();
        injected.addHeader("X-Forwarded-For", "1.2.3.4\r\nFAKE_LOG_ENTRY");
        injected.setRemoteAddr("192.168.1.9");
        assertEquals("192.168.1.9", OpenApiClientIpResolver.resolve(injected));

        MockHttpServletRequest oversized = new MockHttpServletRequest();
        oversized.addHeader("X-Forwarded-For", "a".repeat(120));
        oversized.setRemoteAddr("10.1.2.3");
        assertEquals("10.1.2.3", OpenApiClientIpResolver.resolve(oversized));
    }

    @Test
    void sanitizesAndTruncatesInvalidRemoteAddrToMaxLength() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("bad\r\n" + "x".repeat(100));
        String resolved = OpenApiClientIpResolver.resolve(req);
        assertTrue(resolved.length() <= OpenApiClientIpResolver.MAX_IP_LENGTH);
        assertTrue(!resolved.contains("\r") && !resolved.contains("\n"));
    }

    @Test
    void handlesNullRequestBlankHeadersInvalidForwardedTextDelCharAndEmptyFallback() {
        assertEquals("unknown", OpenApiClientIpResolver.resolve(null));

        // Blank X-Forwarded-For and non-IP X-Real-IP fall back to remoteAddr
        MockHttpServletRequest nonIp = new MockHttpServletRequest();
        nonIp.addHeader("X-Forwarded-For", "   ");
        nonIp.addHeader("X-Real-IP", "not-an-ip-address");
        nonIp.setRemoteAddr("198.51.100.2");
        assertEquals("198.51.100.2", OpenApiClientIpResolver.resolve(nonIp));

        // Malformed brackets and DEL (0x7F) control char rejected
        MockHttpServletRequest malformedBrackets = new MockHttpServletRequest();
        malformedBrackets.addHeader("X-Forwarded-For", "[]");
        malformedBrackets.addHeader("X-Real-IP", "1.2.3.4\u007F");
        malformedBrackets.setRemoteAddr("  \t\u007F  ");
        assertEquals("unknown", OpenApiClientIpResolver.resolve(malformedBrackets));

        // Null/blank remoteAddr falls back to unknown
        MockHttpServletRequest emptyRemote = new MockHttpServletRequest();
        emptyRemote.setRemoteAddr("");
        assertEquals("unknown", OpenApiClientIpResolver.resolve(emptyRemote));
    }
}
