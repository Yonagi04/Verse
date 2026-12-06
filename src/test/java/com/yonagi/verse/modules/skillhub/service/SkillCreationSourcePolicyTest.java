package com.yonagi.verse.modules.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillVersionDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillVersionMapper;
import com.yonagi.verse.modules.skillhub.web.dto.SkillSourceDTO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SkillCreationSourcePolicyTest {
    private final SkillVersionMapper versions = mock(SkillVersionMapper.class);
    private final SkillArtifactMapper artifacts = mock(SkillArtifactMapper.class);
    private final SkillGithubSnapshotCodec json = new SkillGithubSnapshotCodec(new ObjectMapper());
    private final SkillCreationSourcePolicy policy =
            new SkillCreationSourcePolicy(versions, artifacts, json, new SkillGithubSourcePolicy());
    private SkillOwnedDraft owned;
    private SkillArtifactDO artifact;

    @BeforeEach
    void setup() {
        owned =
                new SkillOwnedDraft(
                        SkillTestFixture.publisher(),
                        SkillTestFixture.skill(),
                        SkillTestFixture.draft());
        owned.skill().setStatus("ACTIVE");
        owned.skill().setCurrentVersionId(70L);
        owned.skill().setCreationVersionId(70L);
        SkillVersionDO version = new SkillVersionDO();
        version.setVersionId(70L);
        version.setSkillId(20L);
        version.setArtifactId(40L);
        version.setPublishedBy(1L);
        version.setVersionType("RELEASE");
        when(versions.selectById(70L)).thenReturn(version);
        artifact = SkillTestFixture.artifact();
        when(artifacts.selectById(40L)).thenReturn(artifact);
    }

    @Test
    void zipAndGithubSourcesCannotBeSwitched() {
        artifact.setSourceType("ZIP");
        policy.validate(owned.skill(), "ZIP", null);
        assertThrows(ClientException.class, () -> policy.validate(owned.skill(), "GITHUB", "{}"));
        bind("DEFAULT", "main", "a".repeat(40), "skills/review");
        assertThrows(ClientException.class, () -> policy.validate(owned.skill(), "ZIP", null));
    }

    @Test
    void originalDefaultBranchIsNowExplicitAndOnlyItsCommitMayAdvance() {
        bind("DEFAULT", "original-main", "a".repeat(40), "skills/review");
        var request = policy.request(owned.skill(), 2L);
        assertEquals("BRANCH", request.refType());
        assertEquals("original-main", request.ref());
        assertEquals("skills/review", request.directory());
        policy.validate(
                owned.skill(),
                "GITHUB",
                json.encode(
                        source("1", "BRANCH", "original-main", "b".repeat(40), "skills/review"),
                        8192));
        for (SkillSourceDTO invalid :
                java.util.List.of(
                        source("2", "BRANCH", "original-main", "b".repeat(40), "skills/review"),
                        source("1", "BRANCH", "new-main", "b".repeat(40), "skills/review"),
                        source("1", "BRANCH", "original-main", "b".repeat(40), "other"),
                        source("1", "TAG", "original-main", "b".repeat(40), "skills/review"))) {
            assertThrows(
                    ClientException.class,
                    () -> policy.validate(owned.skill(), "GITHUB", json.encode(invalid, 8192)));
        }
    }

    @Test
    void tagAndCommitRemainFixedAndMissingAnchorNeverGuessesDefaults() {
        bind("TAG", "stable", "a".repeat(40), "");
        assertEquals("stable", policy.request(owned.skill(), 2L).ref());
        bind("COMMIT", "a".repeat(40), "a".repeat(40), "");
        assertEquals("a".repeat(40), policy.request(owned.skill(), 2L).ref());
        owned.skill().setCreationVersionId(null);
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
    }

    @Test
    void downlistedStaleOrPromotionWorkspaceCannotPrepareNewContent() {
        policy.requirePreparing(owned);
        owned.draft().setSourceVersionId(71L);
        assertThrows(ClientException.class, () -> policy.requirePreparing(owned));
        owned.draft().setSourceVersionId(null);
        owned.draft().setBaseSkillRevision(9L);
        assertThrows(ClientException.class, () -> policy.requirePreparing(owned));
        owned.draft().setBaseSkillRevision(0L);
        owned.skill().setStatus("OWNER_UNPUBLISHED");
        assertThrows(ClientException.class, () -> policy.requirePreparing(owned));
    }

    @Test
    void initialSkillCreationAllowsDraftPreparationAndSkipsUpdateSourceValidation() {
        owned.skill().setCurrentVersionId(null);
        owned.skill().setStatus("DRAFT");
        policy.requirePreparing(owned);
        policy.validate(owned.skill(), "ZIP", null);
        owned.skill().setStatus("ACTIVE");
        assertThrows(ClientException.class, () -> policy.requirePreparing(owned));
    }

    @Test
    void corruptedCreationVersionMetadataAndInvalidFixedSourceRequestsAreRejected() {
        SkillVersionDO creation = versions.selectById(70L);
        creation.setSkillId(99L);
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
        creation.setSkillId(20L);
        creation.setVersionType("DRAFT");
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
        creation.setVersionType("RELEASE");
        creation.setPublishedBy(null);
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
        creation.setPublishedBy(2L);
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
        creation.setPublishedBy(1L);
        when(artifacts.selectById(40L)).thenReturn(null);
        assertThrows(ServerException.class, () -> policy.source(owned.skill()));
        when(artifacts.selectById(40L)).thenReturn(artifact);

        // Non-GITHUB or incomplete fixed source cannot generate update request
        artifact.setSourceType("ZIP");
        assertThrows(ClientException.class, () -> policy.request(owned.skill(), 2L));
        artifact.setSourceType("GITHUB");
        artifact.setSourceJson(
                json.encode(source(null, "BRANCH", "main", "a".repeat(40), "dir"), 8192));
        assertThrows(ClientException.class, () -> policy.request(owned.skill(), 2L));
        artifact.setSourceJson(
                json.encode(source("1", "BRANCH", "main", "a".repeat(40), null), 8192));
        assertThrows(ClientException.class, () -> policy.request(owned.skill(), 2L));
        artifact.setSourceJson(
                json.encode(source("1", "BRANCH", null, "a".repeat(40), "dir"), 8192));
        assertThrows(ClientException.class, () -> policy.request(owned.skill(), 2L));
        artifact.setSourceJson(
                json.encode(source("1", "UNKNOWN", "main", "a".repeat(40), "dir"), 8192));
        assertThrows(ServerException.class, () -> policy.request(owned.skill(), 2L));

        // Actual DEFAULT normalizes to BRANCH and repositoryUrl drift is rejected
        bind("BRANCH", "main", "a".repeat(40), "skills/review");
        policy.validate(
                owned.skill(),
                "GITHUB",
                json.encode(
                        source("1", "DEFAULT", "main", "b".repeat(40), "skills/review"), 8192));
        SkillSourceDTO movedUrl =
                new SkillSourceDTO(
                        1,
                        "GITHUB",
                        "https://github.com/other/repo",
                        "1",
                        "main",
                        "BRANCH",
                        "b".repeat(40),
                        "skills/review");
        assertThrows(
                ClientException.class,
                () -> policy.validate(owned.skill(), "GITHUB", json.encode(movedUrl, 8192)));
    }

    private void bind(String type, String ref, String sha, String directory) {
        artifact.setSourceType("GITHUB");
        artifact.setSourceJson(json.encode(source("1", type, ref, sha, directory), 8192));
    }

    private SkillSourceDTO source(
            String id, String type, String ref, String sha, String directory) {
        return new SkillSourceDTO(
                1, "GITHUB", "https://github.com/owner/repo", id, ref, type, sha, directory);
    }
}
