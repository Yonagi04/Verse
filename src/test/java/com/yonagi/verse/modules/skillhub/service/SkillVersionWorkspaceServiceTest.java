package com.yonagi.verse.modules.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.skillhub.domain.SkillErrorCodeEnum;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDraftDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillVersionDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillDraftMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillVersionMapper;
import com.yonagi.verse.modules.skillhub.web.dto.SkillWorkspaceOpenReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillWorkspaceSaveReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionPreviewRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillSourceDTO;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

class SkillVersionWorkspaceServiceTest {
    private static final ValidatorFactory VALIDATORS = Validation.buildDefaultValidatorFactory();
    private final SkillAccessPolicy access = mock(SkillAccessPolicy.class);
    private final SkillDraftMapper drafts = mock(SkillDraftMapper.class);
    private final SkillVersionMapper versions = mock(SkillVersionMapper.class);
    private final SkillArtifactMapper artifacts = mock(SkillArtifactMapper.class);
    private final SkillCreationSourcePolicy sources = mock(SkillCreationSourcePolicy.class);
    private final SkillPublicationSnapshotCodec snapshots =
            new SkillPublicationSnapshotCodec(new ObjectMapper());
    private final SkillGithubSnapshotCodec json = new SkillGithubSnapshotCodec(new ObjectMapper());
    private final SkillIdempotencyService commands = mock(SkillIdempotencyService.class);
    private final SkillVersionPublicationPolicy publication =
            mock(SkillVersionPublicationPolicy.class);
    private final SkillVersionWorkspaceService service =
            new SkillVersionWorkspaceService(
                    access,
                    drafts,
                    versions,
                    artifacts,
                    sources,
                    snapshots,
                    json,
                    commands,
                    publication,
                    VALIDATORS.getValidator());
    private SkillOwnedDraft owned;
    private final AtomicReference<LambdaUpdateWrapper<SkillDraftDO>> mutation =
            new AtomicReference<>();

    @AfterAll
    static void close() {
        VALIDATORS.close();
    }

    @BeforeEach
    void setup() {
        SkillTestFixture.initializeMapping(SkillDraftDO.class, SkillVersionDO.class);
        owned =
                new SkillOwnedDraft(
                        SkillTestFixture.publisher(),
                        SkillTestFixture.skill(),
                        SkillTestFixture.draft());
        owned.skill().setStatus("ACTIVE");
        owned.skill().setCurrentVersionId(70L);
        owned.skill().setVersionSequence(2L);
        SkillOwnedResource resource = new SkillOwnedResource(owned.publisher(), owned.skill());
        when(access.readSkill(1L, 20L)).thenReturn(resource);
        when(access.lockSkill(1L, 20L)).thenReturn(resource);
        when(access.lockDraft(1L, 30L)).thenReturn(owned);
        when(drafts.selectOne(any())).thenAnswer(call -> owned.draft());
        when(drafts.selectByIdForUpdate(30L)).thenReturn(owned.draft());
        when(drafts.update(isNull(), any()))
                .thenAnswer(
                        call -> {
                            mutation.set(call.getArgument(1));
                            return 1;
                        });
        SkillVersionDO release = new SkillVersionDO();
        release.setVersionId(70L);
        release.setReleaseNumber(1);
        release.setDraftNumber(0);
        release.setDeclarationsJson(snapshots.encode(SkillTestFixture.metadata()));
        when(versions.selectById(70L)).thenReturn(release);
        when(sources.source(owned.skill())).thenReturn(SkillSourceDTO.zip());
    }

    @Test
    void readDoesNotWriteOrRefreshThePreparationBaseline() {
        owned.draft().setBaseSkillRevision(4L);
        var response = service.get(1L, 20L);
        assertEquals("4", response.baseSkillRevision());
        assertEquals("0", response.skillRevision());
        verify(drafts, never()).update(isNull(), any());
    }

    @Test
    void activeWorkspaceRequiresExplicitAbandonmentAndStaleRevisionCannotReopen() {
        assertThrows(
                ClientException.class,
                () ->
                        service.open(
                                1L, 20L, new SkillWorkspaceOpenReqDTO("NEW_CONTENT", 0L), "key"));
        owned.draft().setStatus("SUBMITTED");
        assertThrows(
                ClientException.class,
                () ->
                        service.open(
                                1L, 20L, new SkillWorkspaceOpenReqDTO("NEW_CONTENT", 1L), "key"));
        verify(drafts, never()).update(isNull(), any());
    }

    @Test
    void explicitReopenClearsOldTaskAndArtifactAndAdvancesRevision() {
        owned.draft().setStatus("SUBMITTED");
        service.open(1L, 20L, new SkillWorkspaceOpenReqDTO("NEW_CONTENT", 0L), "key");
        String sql = mutation.get().getSqlSet();
        assertTrue(sql.contains("latest_job_id="));
        assertTrue(sql.contains("artifact_id="));
        assertTrue(sql.contains("source_version_id="));
        assertTrue(sql.contains("base_skill_revision="));
        assertTrue(mutation.get().getParamNameValuePairs().containsValue(3L));
    }

    @Test
    void onlyLatestAvailableDraftCanInitializePromotion() {
        owned.draft().setStatus("SUBMITTED");
        SkillVersionDO head = new SkillVersionDO();
        head.setReleaseNumber(2); head.setDraftNumber(1); head.setSequenceNumber(2L);
        head.setVersionId(71L);
        head.setVersionType("DRAFT");
        head.setStatus("BLOCKED");
        head.setArtifactId(40L);
        when(versions.selectOne(any())).thenReturn(head);
        assertThrows(
                ClientException.class,
                () ->
                        service.open(
                                1L, 20L, new SkillWorkspaceOpenReqDTO("LATEST_DRAFT", 0L), "key"));
        head.setStatus("AVAILABLE");
        when(artifacts.selectByIdForUpdate(40L)).thenReturn(SkillTestFixture.artifact());
        service.open(1L, 20L, new SkillWorkspaceOpenReqDTO("LATEST_DRAFT", 0L), "key");
        assertTrue(mutation.get().getSqlSet().contains("source_version_id="));
        assertTrue(mutation.get().getParamNameValuePairs().containsValue(71L));
    }

    @Test
    void notesSaveHasNoMetadataOrPublicStateMutationAndRejectsStaleOrEmptyNotes() {
        service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(2L, "本次说明"));
        assertTrue(mutation.get().getSqlSet().contains("release_notes="));
        assertFalse(mutation.get().getSqlSet().contains("metadata_json="));
        assertThrows(
                ClientException.class,
                () -> service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(1L, "说明")));
        assertThrows(
                ClientException.class,
                () -> service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(2L, " ")));
    }

    @Test
    void platformDisabledHistoryAndDownlistedWritingAreRejected() {
        owned.skill().setStatus("PLATFORM_DISABLED");
        assertThrows(ClientException.class, () -> service.get(1L, 20L));
        owned.skill().setStatus("OWNER_UNPUBLISHED");
        assertEquals("OWNER_UNPUBLISHED", service.get(1L, 20L).skillStatus());
        assertThrows(
                ClientException.class,
                () -> service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(2L, "说明")));
    }

    @Test
    void previewRechecksDigestAndRejectsConcurrentModification() {
        SkillVersionPublicationPolicy.Plan first = mock(SkillVersionPublicationPolicy.Plan.class);
        SkillVersionPublicationPolicy.Plan second = mock(SkillVersionPublicationPolicy.Plan.class);
        when(first.digest()).thenReturn("same-digest");
        when(second.digest()).thenReturn("same-digest");
        SkillVersionPreviewRespDTO expected =
                new SkillVersionPreviewRespDTO(
                        "RELEASE",
                        "v2",
                        "2",
                        "0",
                        "same-digest",
                        "70",
                        "v1",
                        1,
                        0,
                        0,
                        1,
                        "a".repeat(64),
                        SkillSourceDTO.zip(),
                        null,
                        "v1",
                        "说明");
        when(publication.plan(any(), eq("RELEASE"), eq(false))).thenReturn(first, second);
        when(publication.preview(any(), eq(first))).thenReturn(expected);
        assertSame(expected, service.preview(1L, 20L, "RELEASE"));

        when(second.digest()).thenReturn("changed-digest");
        when(publication.plan(any(), eq("RELEASE"), eq(false))).thenReturn(first, second);
        ClientException conflict =
                assertThrows(ClientException.class, () -> service.preview(1L, 20L, "RELEASE"));
        assertEquals(SkillErrorCodeEnum.CONFLICT.code(), conflict.getErrorCode());
    }

    @Test
    void openHandlesIdempotentReplayInvalidStatesPromotionFailuresAndCasConflicts() {
        SkillWorkspaceOpenReqDTO req = new SkillWorkspaceOpenReqDTO("NEW_CONTENT", 0L);
        when(commands.replay(eq(1L), eq("OPEN_VERSION_WORKSPACE"), eq("replay-key"), any(), eq(Long.class)))
                .thenReturn(30L);
        assertEquals("30", service.open(1L, 20L, req, "replay-key").draftId());
        verify(drafts, never()).update(isNull(), any());

        assertThrows(ClientException.class, () -> service.open(1L, 20L, null, "k"));

        owned.skill().setStatus("DRAFT");
        assertThrows(ClientException.class, () -> service.open(1L, 20L, req, "k"));
        owned.skill().setStatus("ACTIVE");

        when(drafts.selectOne(any())).thenReturn(null);
        assertThrows(ClientException.class, () -> service.read(1L, 20L));
        assertThrows(ClientException.class, () -> service.open(1L, 20L, req, "k"));
        when(drafts.selectOne(any())).thenAnswer(call -> owned.draft());

        owned.draft().setStatus("SUBMITTED");
        owned.draft().setRevision(Long.MAX_VALUE);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, req, "k"));
        owned.draft().setRevision(2L);

        // LATEST_DRAFT validation failures
        SkillWorkspaceOpenReqDTO promoteReq = new SkillWorkspaceOpenReqDTO("LATEST_DRAFT", 0L);
        when(versions.selectOne(any())).thenReturn(null);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, promoteReq, "k"));

        SkillVersionDO head = new SkillVersionDO();
        head.setVersionId(71L);
        head.setVersionType("RELEASE");
        head.setStatus("AVAILABLE");
        head.setArtifactId(40L);
        when(versions.selectOne(any())).thenReturn(head);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, promoteReq, "k"));

        head.setVersionType("DRAFT");
        when(artifacts.selectByIdForUpdate(40L)).thenReturn(null);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, promoteReq, "k"));

        SkillArtifactDO artifact = SkillTestFixture.artifact();
        artifact.setOwnerUserId(2L);
        when(artifacts.selectByIdForUpdate(40L)).thenReturn(artifact);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, promoteReq, "k"));

        artifact.setOwnerUserId(1L);
        artifact.setStatus("DELETE_PENDING");
        assertThrows(ClientException.class, () -> service.open(1L, 20L, promoteReq, "k"));

        // CAS conflict on open
        when(drafts.update(isNull(), any())).thenReturn(0);
        assertThrows(ClientException.class, () -> service.open(1L, 20L, req, "k"));
        verify(commands, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void saveRejectsNullInputClosedDraftOverflowAndCasConflict() {
        assertThrows(ClientException.class, () -> service.save(1L, 20L, null));
        owned.draft().setStatus("SUBMITTED");
        assertThrows(
                ClientException.class,
                () -> service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(2L, "说明")));
        owned.draft().setStatus("READY");
        owned.draft().setRevision(Long.MAX_VALUE);
        assertThrows(
                ClientException.class,
                () ->
                        service.save(
                                1L, 20L, new SkillWorkspaceSaveReqDTO(Long.MAX_VALUE, "说明")));
        owned.draft().setRevision(2L);
        when(drafts.update(isNull(), any())).thenReturn(0);
        assertThrows(
                ClientException.class,
                () -> service.save(1L, 20L, new SkillWorkspaceSaveReqDTO(2L, "说明")));
    }

    @Test
    void viewHandlesInitialDraftArtifactMaskingSourceStatusAndPromotionHint() {
        // Initial skill (no current release yet)
        owned.skill().setStatus("DRAFT");
        owned.skill().setCurrentVersionId(null);
        owned.draft().setMetadataJson(null);
        var emptyInitial = service.get(1L, 20L);
        assertNull(emptyInitial.metadata());
        assertNull(emptyInitial.currentVersion());
        assertNull(emptyInitial.nextReleaseVersion());
        assertFalse(emptyInitial.canPromote());

        owned.draft().setMetadataJson(snapshots.encode(SkillTestFixture.metadata()));
        var withMeta = service.get(1L, 20L);
        assertEquals(SkillTestFixture.metadata(), withMeta.metadata());

        // Active skill with valid artifact, valid source draft, and promotable head
        owned.skill().setStatus("ACTIVE");
        owned.skill().setCurrentVersionId(70L);
        owned.skill().setLatestReleaseAt(SkillTestFixture.now());
        owned.draft().setArtifactId(40L);
        owned.draft().setSourceVersionId(71L);
        SkillArtifactDO artifact = SkillTestFixture.artifact();
        artifact.setSourceType("ZIP");
        when(artifacts.selectById(40L)).thenReturn(artifact);

        SkillVersionDO release = versions.selectById(70L);
        release.setStatus("AVAILABLE");
        SkillVersionDO head = new SkillVersionDO();
        head.setVersionId(71L);
        head.setVersionType("DRAFT");
        head.setStatus("AVAILABLE");
        head.setReleaseNumber(2);
        head.setDraftNumber(1);
        head.setPublishedAt(SkillTestFixture.now());
        when(versions.selectById(71L)).thenReturn(head);
        when(versions.selectOne(any())).thenReturn(head);

        var full = service.get(1L, 20L);
        assertEquals("40", full.artifactId());
        assertNotNull(full.source());
        assertNotNull(full.currentReleaseAt());
        assertEquals("v2", full.nextReleaseVersion());
        assertEquals("v2-draft.1", full.latestDraftVersion());
        assertNotNull(full.latestDraftAt());
        assertTrue(full.canPromote());

        // Blocked source version masks artifact
        head.setStatus("BLOCKED");
        assertNull(service.get(1L, 20L).artifactId());
        assertFalse(service.get(1L, 20L).canPromote());
        when(versions.selectById(71L)).thenReturn(null);
        assertNull(service.get(1L, 20L).artifactId());

        // Wrong owner or non-READY artifact masked
        owned.draft().setSourceVersionId(null);
        artifact.setOwnerUserId(2L);
        assertNull(service.get(1L, 20L).artifactId());
        artifact.setOwnerUserId(1L);
        artifact.setStatus("DELETE_PENDING");
        assertNull(service.get(1L, 20L).artifactId());

        // Max release number & mismatched head round disable nextReleaseVersion / canPromote
        head.setStatus("AVAILABLE");
        head.setPublishedAt(null);
        head.setReleaseNumber(3);
        var mismatchRound = service.get(1L, 20L);
        assertFalse(mismatchRound.canPromote());
        assertNull(mismatchRound.latestDraftAt());

        release.setReleaseNumber(Integer.MAX_VALUE);
        var maxRelease = service.get(1L, 20L);
        assertNull(maxRelease.nextReleaseVersion());
        assertFalse(maxRelease.canPromote());

        release.setReleaseNumber(1);
        release.setStatus("BLOCKED");
        assertFalse(service.get(1L, 20L).canPromote());

        head.setVersionType("RELEASE");
        assertNull(service.get(1L, 20L).latestDraftVersion());
    }
}
