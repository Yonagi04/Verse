package com.yonagi.verse.modules.llm.domain.routing;

import com.yonagi.verse.modules.llm.api.ModelOperation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionIdentityTest {

    private final RequestFeatureExtractor extractor = new RequestFeatureExtractor();

    @Test
    void enforcesStrictSourcePriorityForResponsesAndChat() {
        RequestProfile respAll = extractor.extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"resp_abc\",\"prompt_cache_key\":\"pck_123\",\"input\":\"hi\"}",
                ModelOperation.RESPONSES);
        SessionIdentity respId = SessionIdentity.resolve(respAll, "hdr_999");
        assertEquals(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, respId.source());
        assertEquals("resp_abc", respId.key());
        assertTrue(respId.isResponsesBinding());
        assertFalse(respId.isSoftStickiness());
        assertEquals("previous_response_id", respId.metricSourceTag());

        // 无 previous_response_id 时优先 X-Verse-Session-Id，其次 prompt_cache_key
        RequestProfile chatBoth = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":\"shared_key\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        SessionIdentity headerWins = SessionIdentity.resolve(chatBoth, "shared_key");
        assertEquals(SessionIdentity.Source.HEADER_SESSION_ID, headerWins.source());
        assertEquals("shared_key", headerWins.key());
        assertTrue(headerWins.isSoftStickiness());
        assertEquals("header", headerWins.metricSourceTag());
        assertEquals("hdr", headerWins.keySegment());

        SessionIdentity pckOnly = SessionIdentity.resolve(chatBoth, null);
        assertEquals(SessionIdentity.Source.PROMPT_CACHE_KEY, pckOnly.source());
        assertEquals("shared_key", pckOnly.key());
        assertTrue(pckOnly.isSoftStickiness());
        assertEquals("prompt_cache_key", pckOnly.metricSourceTag());
        assertEquals("pck", pckOnly.keySegment());
        assertNotEquals(headerWins.keySegment(), pckOnly.keySegment(), "不同来源相同字符串必须通过来源段隔离");
    }

    @Test
    void invalidPreviousResponseIdNeverFallsBackToSoftStickiness() {
        RequestProfile blankPrev = extractor.extract(
                "{\"model\":\"auto\",\"previous_response_id\":\"   \",\"prompt_cache_key\":\"pck_ok\",\"input\":\"hi\"}",
                ModelOperation.RESPONSES);
        SessionIdentity id = SessionIdentity.resolve(blankPrev, "hdr_ok");
        assertEquals(SessionIdentity.Source.PREVIOUS_RESPONSE_ID, id.source());
        assertTrue(id.isResponsesBinding());
        assertTrue(id.isInvalidPreviousResponseId());
        assertFalse(id.isPresent());
        assertNull(id.key());
    }

    @Test
    void invalidPromptCacheKeyIsSkippedOnlyWhenHigherPriorityAbsentAndToStringRedactsSecrets() {
        RequestProfile badPck = extractor.extract(
                "{\"model\":\"auto\",\"prompt_cache_key\":12345,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                ModelOperation.CHAT_COMPLETIONS);
        SessionIdentity skipped = SessionIdentity.resolve(badPck, null);
        assertEquals(SessionIdentity.Source.PROMPT_CACHE_KEY, skipped.source());
        assertTrue(skipped.isInvalidPromptCacheKey());
        assertFalse(skipped.isSoftStickiness());
        assertNull(skipped.key());

        // 若存在有效 X-Verse-Session-Id，高优先级生效，不因无效 prompt_cache_key 报 invalid_skipped
        SessionIdentity headerOverridesBadPck = SessionIdentity.resolve(badPck, "secret_sess_99");
        assertEquals(SessionIdentity.Source.HEADER_SESSION_ID, headerOverridesBadPck.source());
        assertTrue(headerOverridesBadPck.isSoftStickiness());
        assertFalse(headerOverridesBadPck.isInvalidPromptCacheKey());
        assertFalse(headerOverridesBadPck.toString().contains("secret_sess_99"),
                "SessionIdentity.toString() 严禁泄露原始会话键值");
    }

    @Test
    void cooldownReasonMergeRespectsExpiryLongerDeadlineAndSeverityPriority() {
        long now = 10_000L;
        assertEquals(CooldownReason.NONE, CooldownReason.merge(
                9_000L, CooldownReason.AUTH_FAILURE, 9_500L, CooldownReason.RATE_LIMIT, now));
        assertEquals(CooldownReason.RATE_LIMIT, CooldownReason.merge(
                15_000L, CooldownReason.AUTH_FAILURE, 20_000L, CooldownReason.RATE_LIMIT, now));
        // 截止时间相同时按 AUTH_FAILURE > SERVER_ERROR > RATE_LIMIT 合并
        assertEquals(CooldownReason.AUTH_FAILURE, CooldownReason.merge(
                20_000L, CooldownReason.RATE_LIMIT, 20_000L, CooldownReason.AUTH_FAILURE, now));
        assertEquals(CooldownReason.SERVER_ERROR, CooldownReason.merge(
                20_000L, CooldownReason.RATE_LIMIT, 20_000L, CooldownReason.SERVER_ERROR, now));
    }
}
