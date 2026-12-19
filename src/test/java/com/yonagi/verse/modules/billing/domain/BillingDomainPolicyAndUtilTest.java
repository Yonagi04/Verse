package com.yonagi.verse.modules.billing.domain;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import com.yonagi.verse.modules.billing.infra.provider.FormUrlEncodedDecoder;
import com.yonagi.verse.modules.billing.web.BoundedRequestBodyReader;
import com.yonagi.verse.modules.tenant.api.TenantPlanTier;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BillingDomainPolicyAndUtilTest {

    @Test
    void pricingPolicyReturnsAuthoritativeCnyAndUsdMinorAmounts() {
        assertEquals(29900L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.STANDARD, BillingCycle.MONTHLY, BillingCurrency.CNY));
        assertEquals(286800L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.STANDARD, BillingCycle.YEARLY, BillingCurrency.CNY));
        assertEquals(99900L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.PREMIUM, BillingCycle.MONTHLY, BillingCurrency.CNY));
        assertEquals(958800L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.PREMIUM, BillingCycle.YEARLY, BillingCurrency.CNY));

        assertEquals(4200L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.STANDARD, BillingCycle.MONTHLY, BillingCurrency.USD));
        assertEquals(39900L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.STANDARD, BillingCycle.YEARLY, BillingCurrency.USD));
        assertEquals(13900L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.PREMIUM, BillingCycle.MONTHLY, BillingCurrency.USD));
        assertEquals(132900L, BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.PREMIUM, BillingCycle.YEARLY, BillingCurrency.USD));

        assertEquals(2, BillingPricingPolicy.catalogForCurrency(BillingCurrency.USD).size());
        assertTrue(BillingPricingPolicy.buildOrderSubject(
                BillingOrderType.RENEW, TenantPlanTier.PREMIUM, BillingCycle.YEARLY).contains("续费"));
        assertThrows(ClientException.class, () -> BillingPricingPolicy.resolveAmountMinor(
                TenantPlanTier.FREE, BillingCycle.MONTHLY, BillingCurrency.CNY));
    }

    @Test
    void moneyConverterHandlesExactMinorAndRejectsSubCentsOrNonPositive() {
        assertEquals("299.00", BillingMoneyConverter.minorToMajorString(29900L));
        assertEquals("0.01", BillingMoneyConverter.minorToMajorString(1L));
        assertEquals(29900L, BillingMoneyConverter.majorStringToMinorExact("299.00"));
        assertEquals(29900L, BillingMoneyConverter.majorStringToMinorExact("299"));
        assertEquals(4250L, BillingMoneyConverter.majorStringToMinorExact("42.5"));

        assertThrows(IllegalArgumentException.class, () -> BillingMoneyConverter.minorToMajorString(0L));
        assertThrows(IllegalArgumentException.class, () -> BillingMoneyConverter.majorStringToMinorExact("0.00"));
        assertThrows(IllegalArgumentException.class, () -> BillingMoneyConverter.majorStringToMinorExact("12.345"));
        assertThrows(IllegalArgumentException.class, () -> BillingMoneyConverter.majorStringToMinorExact("abc"));
    }

    @Test
    void orderNoGeneratorProducesFixedLengthUniqueOrderNumbers() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-19T02:30:00Z"), ZoneId.of("Asia/Shanghai"));
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            String orderNo = BillingOrderNoGenerator.nextOrderNo(fixed);
            assertTrue(orderNo.startsWith("BO20261219103000"));
            assertEquals(26, orderNo.length());
            seen.add(orderNo);
        }
        assertEquals(50, seen.size());

        String refundNo = BillingRefundNoGenerator.nextRefundNo(fixed);
        assertTrue(refundNo.startsWith("BR20261219103000"));
        assertEquals(26, refundNo.length());
        assertTrue(BillingOrderStatus.REFUNDED.isTerminal());
        assertTrue(BillingOrderStatus.REFUNDING.isWebhookSettled());
        assertTrue(BillingOrderStatus.CANCELED.isClosedWithoutPayment());
        assertTrue(BillingRefundStatus.SUCCEEDED.isTerminal());
        assertEquals(BillingRefundStatus.PROCESSING, BillingRefundStatus.fromCode("processing"));
    }

    @Test
    void formUrlEncodedDecoderDecodesUtf8AndMergesDuplicateKeys() {
        byte[] raw = "out_trade_no=BO123&subject=Verse%20Pro&tag=a&tag=b&empty=".getBytes(StandardCharsets.UTF_8);
        Map<String, String> decoded = FormUrlEncodedDecoder.decode(raw, "UTF-8");
        assertEquals("BO123", decoded.get("out_trade_no"));
        assertEquals("Verse Pro", decoded.get("subject"));
        assertEquals("a,b", decoded.get("tag"));
        assertEquals("", decoded.get("empty"));
    }

    @Test
    void boundedRequestBodyReaderAcceptsExactLimitAndRejectsOverflow() throws Exception {
        byte[] exact = "12345".getBytes(StandardCharsets.UTF_8);
        assertEquals(5, BoundedRequestBodyReader.readBounded(new ByteArrayInputStream(exact), 5).length);

        byte[] overflow = "123456".getBytes(StandardCharsets.UTF_8);
        assertThrows(BoundedRequestBodyReader.PayloadTooLargeException.class, () ->
                BoundedRequestBodyReader.readBounded(new ByteArrayInputStream(overflow), 5));
    }

    @Test
    void billingPropertiesValidatesUrlsAndProxySchemes() {
        assertEquals("https://api.example.com",
                BillingProperties.normalizeHttpBaseUrl("https://api.example.com///", "test"));
        assertThrows(IllegalArgumentException.class, () ->
                BillingProperties.normalizeHttpBaseUrl("", "test"));
        assertThrows(IllegalArgumentException.class, () ->
                BillingProperties.normalizeHttpBaseUrl("ftp://example.com", "test"));

        assertNull(BillingProperties.parseValidatedProxyUri(" ", false));
        URI httpProxy = BillingProperties.parseValidatedProxyUri("http://127.0.0.1:7890", false);
        assertEquals("127.0.0.1", httpProxy.getHost());
        assertEquals(7890, httpProxy.getPort());
        assertThrows(IllegalArgumentException.class, () ->
                BillingProperties.parseValidatedProxyUri("socks5://127.0.0.1:7890", false));
        URI socksProxy = BillingProperties.parseValidatedProxyUri("socks5://127.0.0.1:7890", true);
        assertEquals("socks5", socksProxy.getScheme());
    }
}
