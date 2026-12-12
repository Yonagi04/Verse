package com.yonagi.verse.modules.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yonagi.verse.modules.skillhub.web.dto.SkillPublicationRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionReceiptRespDTO;

import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;

class SkillPublicationWriterTest {
    private final SkillVersionPublicationPolicy policy = mock(SkillVersionPublicationPolicy.class);
    private final SkillVersionWriter writer = mock(SkillVersionWriter.class);
    private final SkillPublicationWriter adapter = new SkillPublicationWriter(policy, writer);

    @Test
    void publishAdaptsInitialReleaseThroughVersionPolicyAndWriter() {
        SkillOwnedDraft owned =
                new SkillOwnedDraft(
                        SkillTestFixture.publisher(),
                        SkillTestFixture.skill(),
                        SkillTestFixture.draft());
        SkillVersionPublicationPolicy.Plan plan = mock(SkillVersionPublicationPolicy.Plan.class);
        SkillVersionReceiptRespDTO receipt =
                new SkillVersionReceiptRespDTO(
                        "20",
                        "70",
                        "RELEASE",
                        "v1",
                        "1",
                        SkillTestFixture.now().atOffset(ZoneOffset.UTC),
                        null,
                        "60",
                        "80");
        when(policy.plan(owned, "RELEASE", true)).thenReturn(plan);
        when(writer.publish(owned, plan, "key", "hash")).thenReturn(receipt);

        SkillPublicationRespDTO result =
                adapter.publish(
                        owned,
                        SkillTestFixture.artifact(),
                        SkillTestFixture.metadata(),
                        "key",
                        "hash");

        assertEquals(
                new SkillPublicationRespDTO(
                        "20",
                        "60",
                        "80",
                        "70",
                        "APPROVED",
                        "LOCAL_AUTO",
                        "PUBLISHED",
                        "author",
                        "test-skill"),
                result);
        verify(policy).plan(owned, "RELEASE", true);
        verify(writer).publish(owned, plan, "key", "hash");
    }
}
