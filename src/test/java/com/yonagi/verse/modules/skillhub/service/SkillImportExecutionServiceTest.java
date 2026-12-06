package com.yonagi.verse.modules.skillhub.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactFileDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDraftDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillImportTaskDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactFileMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillDraftMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillImportTaskMapper;
import com.yonagi.verse.modules.skillhub.web.dto.SkillGithubCandidateDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillGithubSourceOptionDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillSourceDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillValidationIssueDTO;
import com.yonagi.verse.modules.skillhub.domain.port.SkillValidatedFile;
import com.yonagi.verse.modules.skillhub.domain.port.SkillValidationReport;
import com.yonagi.verse.modules.identity.api.AccountAvailabilityPort;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

class SkillImportExecutionServiceTest {
    private final SkillAccessPolicy access = mock(SkillAccessPolicy.class);
    private final SkillCreationSourcePolicy creationSource = mock(SkillCreationSourcePolicy.class);
    private final AccountAvailabilityPort accounts = mock(AccountAvailabilityPort.class);
    private final SkillImportTaskMapper tasks = mock(SkillImportTaskMapper.class);
    private final SkillDraftMapper drafts = mock(SkillDraftMapper.class);
    private final SkillArtifactMapper artifacts = mock(SkillArtifactMapper.class);
    private final SkillArtifactFileMapper files = mock(SkillArtifactFileMapper.class);
    private final com.yonagi.verse.modules.skillhub.infra.mapper.SkillGithubSourceMapper githubSources =
            mock(com.yonagi.verse.modules.skillhub.infra.mapper.SkillGithubSourceMapper.class);
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final SkillImportExecutionService service =
            new SkillImportExecutionService(
                    access,
                    creationSource,
                    accounts,
                    tasks,
                    drafts,
                    artifacts,
                    files,
                    objectMapper,
                    githubSources,
                    new SkillGithubSnapshotCodec(objectMapper),
                    new SkillPublicationSnapshotCodec(objectMapper));
    private final com.yonagi.verse.modules.skillhub.infra.entity.SkillDO skill = SkillTestFixture.skill();
    private final SkillDraftDO draft = SkillTestFixture.draft();
    private final SkillImportTaskDO task = SkillTestFixture.task();

    @BeforeEach
    void queued() {
        SkillTestFixture.initializeMapping(SkillDraftDO.class, SkillImportTaskDO.class,
                com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO.class);
        draft.setLatestJobId(50L);
        task.setStatus("QUEUED");
        task.setSourceKey("skillhub/v1/source/50/source.zip");
        task.setSourceSha256("a".repeat(64));
        task.setSourceBytes(3L);
        when(tasks.selectById(50L)).thenReturn(task);
        when(tasks.selectByIdForUpdate(50L)).thenReturn(task);
        when(drafts.selectById(30L)).thenReturn(draft);
        when(access.lockDraft(1L, 30L))
                .thenReturn(new SkillOwnedDraft(SkillTestFixture.publisher(), skill, draft));
        when(accounts.isAccountActive(1L)).thenReturn(true);
        task.setSourceType("ZIP"); task.setPhase("VALIDATE");
    }

    @Test
    void resolvedSourceWaitsForHumanConfirmationAndCannotBeReplayedByLateLease() {
        task.setSourceType("GITHUB"); task.setPhase("RESOLVE");
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        var source = new com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO(); source.setJobId(50L);
        when(githubSources.selectById(50L)).thenReturn(source);
        var origin =
                new SkillSourceDTO(
                        1,
                        "GITHUB",
                        "https://github.com/a/b",
                        "99",
                        "main",
                        "BRANCH",
                        "a".repeat(40),
                        "");
        var choices = List.of(new SkillGithubSourceOptionDTO("option",origin,"b".repeat(40)));
        var claim = service.claim(50L);
        assertThrows(ClientException.class, () -> service.resolved(claim,List.of()));
        task.setErrorCode("SOURCE_UNAVAILABLE"); task.setPublicReason("旧错误");
        service.resolved(claim,choices);
        assertEquals("WAITING_CONFIRMATION",task.getStatus()); assertNull(task.getLeaseUntil());
        assertTrue(task.getWaitUntil().isAfter(SkillTestFixture.now().plusDays(6)));
        var saved = new SkillGithubSnapshotCodec(new ObjectMapper()).list(source.getSourceOptionsJson(),
                new com.fasterxml.jackson.core.type.TypeReference<List<SkillGithubSourceOptionDTO>>() { });
        assertEquals("a".repeat(40),saved.getFirst().source().commitSha());
        assertNull(task.getErrorCode()); assertNull(task.getPublicReason()); assertNull(draft.getArtifactId());
        assertThrows(ClientException.class, () -> service.resolved(claim,choices));
    }

    @Test
    void multipleCandidatesPauseWithNewDraftRevisionAndNoArtifactBinding() {
        var source = githubFetchSource(); var claim = service.claim(50L);
        var candidate = githubCandidate("one",true);
        assertFalse(
                service.fetched(
                        claim,
                        "archive",
                        "a".repeat(64),
                        10L,
                        "tree",
                        "b".repeat(64),
                        "c".repeat(64),
                        List.of(candidate, githubCandidate("two", true))));
        assertEquals("WAITING_SELECTION",task.getStatus()); assertEquals("SELECT",task.getPhase());
        assertEquals(3L,draft.getRevision()); assertNull(source.getSelectedCandidateId());
        assertEquals("tree",source.getTreeKey()); assertEquals("archive",task.getSourceKey());
        assertNull(draft.getArtifactId());
        assertThrows(
                ClientException.class,
                () ->
                        service.fetched(
                                claim, "late", "a", 1L, "late-tree", "b", "c", List.of(candidate)));
        assertEquals("archive",task.getSourceKey());
    }

    @Test
    void uniqueValidCandidateRetainsFetchBudgetWhileInvalidCandidateFailsWithRelativeIssue() {
        var source = githubFetchSource(); var claim = service.claim(50L);
        var deadline = task.getProcessingDeadline(); var token = task.getExecutionToken();
        assertTrue(
                service.fetched(
                        claim,
                        "archive",
                        "a".repeat(64),
                        10L,
                        "tree",
                        "b",
                        "c",
                        List.of(githubCandidate("one", true))));
        assertEquals("RUNNING",task.getStatus()); assertEquals("FETCH",task.getPhase());
        assertEquals("one", source.getSelectedCandidateId());
        assertEquals(deadline,task.getProcessingDeadline());
        assertEquals(token,task.getExecutionToken()); assertNull(task.getWaitUntil());
        assertFalse(
                service.fetched(
                        claim,
                        "archive",
                        "a".repeat(64),
                        10L,
                        "tree",
                        "b",
                        "c",
                        List.of(githubCandidate("one", false))));
        assertEquals("FAILED", task.getStatus());
        assertEquals("INVALID_SKILL_MARKDOWN", task.getErrorCode());
        assertTrue(source.getValidationIssuesJson().contains("one/SKILL.md"));
        assertNull(draft.getArtifactId());
    }

    @Test
    void cancelledOrReplacedGithubClaimCannotWriteSourceSnapshotsOrFailure() {
        var source = githubFetchSource(); var claim = service.claim(50L);
        task.setExecutionToken("replacement");
        assertThrows(
                ClientException.class,
                () ->
                        service.fetched(
                                claim,
                                "late",
                                "a",
                                1L,
                                "tree",
                                "b",
                                "c",
                                List.of(githubCandidate("one", true))));
        service.githubFailed(
                claim,
                new com.yonagi.verse.modules.skillhub.domain.port.SkillGithubSourceException(
                        "SOURCE_UNAVAILABLE", "暂不可用", true, null));
        assertEquals("RUNNING",task.getStatus()); assertNull(source.getCandidatesJson());
        assertNull(source.getTreeKey()); assertNull(draft.getArtifactId());
    }

    private com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO githubFetchSource() {
        task.setSourceType("GITHUB"); task.setPhase("FETCH");
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        var source = new com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO(); source.setJobId(50L);
        when(githubSources.selectById(50L)).thenReturn(source); return source;
    }

    private SkillGithubCandidateDTO githubCandidate(String name, boolean valid) {
        return new SkillGithubCandidateDTO(
                name,
                name,
                name,
                "说明",
                1,
                10L,
                valid,
                valid
                        ? List.of()
                        : List.of(
                                new SkillValidationIssueDTO(
                                        "INVALID_SKILL_MARKDOWN",
                                        name + "/SKILL.md",
                                        null,
                                        "声明错误")));
    }

    @Test
    void githubQueueWaitingDoesNotConsumeExecutionDeadlineAndResolveLeaseIsShort() {
        task.setSourceType("GITHUB"); task.setPhase("RESOLVE");
        task.setSourceKey(null); task.setSourceSha256(null); task.setSourceBytes(null);
        task.setCreateTime(SkillTestFixture.now().minusMinutes(5));
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(5));
        LocalDateTime before = SkillTestFixture.now();
        SkillExecutionClaim claim = service.claim(50L);
        assertNotNull(claim); assertEquals("RESOLVE", claim.phase());
        assertTrue(task.getProcessingDeadline().isAfter(before.plusSeconds(19)));
        assertTrue(task.getLeaseUntil().isBefore(before.plusSeconds(6)));
        LocalDateTime fixed = task.getProcessingDeadline();
        service.githubFailed(claim, new com.yonagi.verse.modules.skillhub.domain.port.SkillGithubSourceException(
                "SOURCE_UNAVAILABLE", "稍后重试", true, null));
        task.setNextRetryAt(SkillTestFixture.now().minusSeconds(1));
        assertNotNull(service.claim(50L)); assertEquals(fixed, task.getProcessingDeadline());
    }

    @Test
    void githubExpiredQueueAndRateLimitBeyondBudgetBecomeVisibleFailures() {
        task.setSourceType("GITHUB"); task.setPhase("RESOLVE");
        task.setQueueDeadline(SkillTestFixture.now().minusSeconds(1));
        assertNull(service.claim(50L)); assertEquals("QUEUE_TIMEOUT", task.getErrorCode());
        task.setStatus("QUEUED"); task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        SkillExecutionClaim claim = service.claim(50L);
        service.githubFailed(
                claim,
                new com.yonagi.verse.modules.skillhub.domain.port.SkillGithubSourceException(
                        "GITHUB_RATE_LIMITED",
                        "GitHub限流",
                        true,
                        java.time.Instant.now().plusSeconds(3600)));
        assertEquals("FAILED", task.getStatus());
        assertEquals("GITHUB_RATE_LIMITED", task.getErrorCode());
        assertTrue(task.getNextRetryAt().isAfter(SkillTestFixture.now().plusMinutes(59)));
    }

    @Test
    void githubCompletionBindsSelectedImmutableSourceAndClearsAllPriorAuthorizationsAndErrors() {
        task.setSourceType("GITHUB"); task.setPhase("FETCH");
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        task.setErrorCode("SOURCE_UNAVAILABLE"); task.setPublicReason("旧错误");
        SkillGithubSnapshotCodec codec = new SkillGithubSnapshotCodec(objectMapper);
        var source = new com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO();
        source.setJobId(50L); source.setSelectedCandidateId("one");
        var fixed = new SkillSourceDTO(1, "GITHUB", "https://github.com/a/b", "99",
                "main", "BRANCH", "a".repeat(40), "skills");
        source.setConfirmedSourceJson(codec.encode(new SkillGithubSourceOptionDTO("option", fixed,
                "b".repeat(40)), 8192));
        source.setCandidatesJson(codec.encode(List.of(new SkillGithubCandidateDTO("one",
                "skills/one", "one", "说明", 1, 10L, true, List.of())), 256 * 1024));
        when(githubSources.selectById(50L)).thenReturn(source);
        SkillPublicationSnapshotCodec metadata = new SkillPublicationSnapshotCodec(new ObjectMapper());
        draft.setMetadataJson(metadata.encode(SkillTestFixture.metadata()));
        service.complete(service.claim(50L), report(), "skillhub/v1/artifact/50/result.zip");
        ArgumentCaptor<SkillArtifactDO> artifact = ArgumentCaptor.forClass(SkillArtifactDO.class);
        verify(artifacts).insert(artifact.capture());
        var origin = codec.source(artifact.getValue().getSourceType(), artifact.getValue().getSourceJson());
        assertEquals("skills/one", origin.directory());
        assertEquals("a".repeat(40), origin.commitSha());
        assertFalse(metadata.decode(draft.getMetadataJson()).distributionAuthorized());
        assertFalse(metadata.decode(draft.getMetadataJson()).declarationsConfirmed());
        assertEquals("READY", draft.getStatus()); assertEquals("SUCCEEDED", task.getStatus());
        assertNull(task.getErrorCode()); assertNull(task.getPublicReason());
    }

    @Test
    void oldTaskThatOnlyJustFinishedUploadingCanStartInspection() {
        task.setCreateTime(SkillTestFixture.now().minusHours(5));
        task.setNextRetryAt(SkillTestFixture.now().minusSeconds(1));
        SkillExecutionClaim claim = service.claim(50L);
        assertNotNull(claim);
        assertEquals("RUNNING", task.getStatus());
        assertEquals(1, task.getAttemptCount());
    }

    @Test
    void claimsOnceAndExpiredLeaseGetsNewTokenThatRejectsOldResult() {
        SkillExecutionClaim original = service.claim(50L);
        assertEquals("RUNNING", task.getStatus());
        assertEquals(1, task.getAttemptCount());
        assertNull(service.claim(50L));
        task.setLeaseUntil(SkillTestFixture.now().minusSeconds(1));
        SkillExecutionClaim replacement = service.claim(50L);
        assertNotEquals(original.token(), replacement.token());
        assertEquals(2, task.getAttemptCount());
        assertThrows(
                ClientException.class,
                () -> service.complete(original, report(), "skillhub/v1/artifact/old.zip"));
        verify(artifacts, never()).insert(any(SkillArtifactDO.class));
    }

    @Test
    void successfulCurrentTokenCreatesImmutableSnapshotAndReadiesSameDraft() {
        SkillExecutionClaim claim = service.claim(50L);
        service.complete(claim, report(), "skillhub/v1/artifact/50/output.zip");
        ArgumentCaptor<SkillArtifactDO> artifact = ArgumentCaptor.forClass(SkillArtifactDO.class);
        ArgumentCaptor<SkillArtifactFileDO> file = ArgumentCaptor.forClass(SkillArtifactFileDO.class);
        verify(artifacts).insert(artifact.capture());
        verify(files).insert(file.capture());
        assertEquals("READY", draft.getStatus());
        assertEquals(3L, draft.getRevision());
        assertEquals(artifact.getValue().getArtifactId(), draft.getArtifactId());
        assertEquals("SUCCEEDED", task.getStatus());
        assertEquals("# 测试", artifact.getValue().getSkillMarkdown());
        assertEquals("SKILL.md", file.getValue().getRelativePath());
        assertEquals(artifact.getValue().getArtifactId(), file.getValue().getArtifactId());
    }

    @Test
    void cancelledOrSupersededDraftCannotRenewOrPublishLateArtifact() {
        SkillExecutionClaim claim = service.claim(50L);
        draft.setStatus("CANCELLED");
        assertFalse(service.renew(claim));
        assertThrows(
                ClientException.class,
                () -> service.complete(claim, report(), "skillhub/v1/artifact/late.zip"));
        draft.setStatus("EDITING");
        draft.setLatestJobId(51L);
        assertFalse(service.renew(claim));
        verify(artifacts, never()).insert(any(SkillArtifactDO.class));
    }

    @Test
    void dependencyFailuresRetryButContentRejectionAndExhaustionAreTerminal() {
        SkillExecutionClaim claim = service.claim(50L);
        service.fail(claim, false, "CHECK_UNAVAILABLE", "稍后重试");
        assertEquals("RETRY_WAIT", task.getStatus());
        task.setNextRetryAt(SkillTestFixture.now().minusSeconds(1));
        claim = service.claim(50L);
        service.fail(claim, true, "SECRET_DETECTED", "包含秘密");
        assertEquals("FAILED", task.getStatus());
        assertEquals("SECRET_DETECTED", task.getErrorCode());
        task.setStatus("QUEUED");
        task.setAttemptCount(3);
        task.setNextRetryAt(SkillTestFixture.now().minusSeconds(1));
        assertNull(service.claim(50L));
        assertEquals("FAILED", task.getStatus());
    }

    @Test
    void disabledOwnerAndCorruptSourceCannotEnterReady() {
        when(accounts.isAccountActive(1L)).thenReturn(false);
        assertNull(service.claim(50L));
        verify(artifacts, never()).insert(any(SkillArtifactDO.class));
        when(accounts.isAccountActive(1L)).thenReturn(true);
        task.setSourceBytes(null);
        assertNull(service.claim(50L));
        assertEquals("FAILED", task.getStatus());
        assertEquals("INVALID_SOURCE", task.getErrorCode());
    }

    @Test
    void explicitUploadDeadlineOverridesOldCreationAndSurvivesRetry() {
        LocalDateTime created = SkillTestFixture.now().minusHours(5);
        LocalDateTime deadline = SkillTestFixture.now().plusMinutes(8);
        task.setCreateTime(created);
        task.setProcessingDeadline(deadline);
        SkillExecutionClaim original = service.claim(50L);
        assertNotNull(original);
        service.fail(original, false, "CHECK_UNAVAILABLE", "正在重试");
        assertEquals("RETRY_WAIT", task.getStatus());
        assertEquals(deadline, task.getProcessingDeadline());
        task.setNextRetryAt(SkillTestFixture.now().minusSeconds(1));
        SkillExecutionClaim replacement = service.claim(50L);
        assertNotNull(replacement);
        assertNotEquals(original.token(), replacement.token());
        assertEquals(deadline, task.getProcessingDeadline());
        assertEquals(created, task.getCreateTime());
    }

    @Test
    void legacyQueuedDeadlineIsFixedBeforeNextRetryTimeChanges() {
        LocalDateTime queuedAt = SkillTestFixture.now().minusMinutes(2);
        task.setCreateTime(SkillTestFixture.now().minusHours(5));
        task.setNextRetryAt(queuedAt);
        SkillExecutionClaim claim = service.claim(50L);
        assertEquals(queuedAt.plusMinutes(10), task.getProcessingDeadline());
        service.fail(claim, false, "CHECK_UNAVAILABLE", "正在重试");
        assertEquals(queuedAt.plusMinutes(10), task.getProcessingDeadline());
        assertTrue(task.getNextRetryAt().isAfter(queuedAt));
    }

    @Test
    void expiredQueueFailsWithoutConsumingAnAttempt() {
        task.setProcessingDeadline(SkillTestFixture.now().minusNanos(1));
        assertNull(service.claim(50L));
        assertEquals("FAILED", task.getStatus());
        assertEquals("CHECK_TIMEOUT", task.getErrorCode());
        assertEquals(0, task.getAttemptCount());
        assertFalse(task.getPublicReason().contains("多次"));
        assertFalse(task.getPublicReason().contains("正在"));
    }

    @Test
    void leaseNeverExtendsBeyondRemainingProcessingWindow() {
        LocalDateTime deadline = SkillTestFixture.now().plusSeconds(15);
        task.setProcessingDeadline(deadline);
        SkillExecutionClaim claim = service.claim(50L);
        assertEquals(deadline, task.getLeaseUntil());
        when(tasks.update(any(), any())).thenReturn(1);
        assertTrue(service.renew(claim));
        assertEquals(deadline, task.getProcessingDeadline());
        assertEquals(1, task.getAttemptCount());
    }

    @Test
    void expiredProcessingWindowRejectsHeartbeatAndCompletionDespiteLiveLease() {
        SkillExecutionClaim claim = service.claim(50L);
        task.setProcessingDeadline(SkillTestFixture.now().minusSeconds(1));
        task.setLeaseUntil(SkillTestFixture.now().plusSeconds(30));
        assertFalse(service.renew(claim));
        assertThrows(
                ClientException.class,
                () -> service.complete(claim, report(), "skillhub/v1/artifact/late.zip"));
        verify(artifacts, never()).insert(any(SkillArtifactDO.class));
        assertNull(draft.getArtifactId());
        service.fail(claim, false, "CHECK_UNAVAILABLE", "正在重试");
        assertEquals("FAILED", task.getStatus());
        assertEquals("CHECK_TIMEOUT", task.getErrorCode());
        assertFalse(task.getPublicReason().contains("正在"));
    }

    @Test
    void finalDependencyAttemptReportsExhaustionInsteadOfPromisingAnotherRetry() {
        task.setAttemptCount(2);
        SkillExecutionClaim claim = service.claim(50L);
        service.fail(claim, false, "CHECK_UNAVAILABLE", "正在重试");
        assertEquals("FAILED", task.getStatus());
        assertEquals("CHECK_RETRY_EXHAUSTED", task.getErrorCode());
        assertTrue(task.getPublicReason().contains("已停止重试"));
        assertNull(service.claim(50L));
        assertEquals(3, task.getAttemptCount());
    }

    @Test
    void contentRejectionKeepsItsReasonOnFinalAttempt() {
        task.setAttemptCount(2);
        SkillExecutionClaim claim = service.claim(50L);
        service.fail(claim, true, "SECRET_DETECTED", "包含秘密");
        assertEquals("FAILED", task.getStatus());
        assertEquals("SECRET_DETECTED", task.getErrorCode());
        assertEquals("包含秘密", task.getPublicReason());
    }

    @Test
    void legacyAlreadyRunningTaskUsesOriginalFixedDeadline() {
        LocalDateTime created = SkillTestFixture.now().minusMinutes(11);
        task.setCreateTime(created);
        task.setStatus("RUNNING");
        task.setAttemptCount(1);
        task.setExecutionToken("old");
        task.setLeaseUntil(SkillTestFixture.now().minusSeconds(1));
        assertNull(service.claim(50L));
        assertEquals("CHECK_TIMEOUT", task.getErrorCode());
        assertEquals(created.plusMinutes(10), task.getProcessingDeadline());
        assertEquals(1, task.getAttemptCount());
    }

    @Test
    void historicalTerminalTaskIsNotRevivedOrGivenANewDeadline() {
        task.setStatus("FAILED");
        task.setCreateTime(SkillTestFixture.now().minusHours(5));
        task.setErrorCode("CHECK_UNAVAILABLE");
        assertNull(service.claim(50L));
        assertEquals("FAILED", task.getStatus());
        assertEquals("CHECK_UNAVAILABLE", task.getErrorCode());
        assertNull(task.getProcessingDeadline());
        verify(tasks, never()).updateById(any(SkillImportTaskDO.class));
    }

    @Test
    void fixedSourceUpdateAutoConfirmsSingleOptionAndRejectsAmbiguousSource() {
        task.setSourceType("GITHUB");
        task.setPhase("RESOLVE");
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        skill.setStatus("ACTIVE");
        when(creationSource.updating(skill)).thenReturn(true);
        var source = new com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO();
        source.setJobId(50L);
        when(githubSources.selectById(50L)).thenReturn(source);
        var origin =
                new SkillSourceDTO(
                        1,
                        "GITHUB",
                        "https://github.com/a/b",
                        "99",
                        "main",
                        "BRANCH",
                        "a".repeat(40),
                        "skills/one");
        var first = new SkillGithubSourceOptionDTO("opt1", origin, "b".repeat(40));
        var second = new SkillGithubSourceOptionDTO("opt2", origin, "c".repeat(40));
        SkillExecutionClaim claim = service.claim(50L);

        var ambiguous =
                assertThrows(
                        com.yonagi.verse.modules.skillhub.domain.port.SkillGithubSourceException.class,
                        () -> service.resolved(claim, List.of(first, second)));
        assertEquals("SOURCE_CHANGED", ambiguous.code());
        assertFalse(ambiguous.retryable());

        service.resolved(claim, List.of(first));
        assertEquals("QUEUED", task.getStatus());
        assertEquals("FETCH", task.getPhase());
        assertEquals(0, task.getAttemptCount());
        assertNull(task.getProcessingDeadline());
        assertNull(task.getLeaseUntil());
        assertNotNull(source.getConfirmedSourceJson());
        verify(creationSource).validate(any(), any(), any());
    }

    @Test
    void fixedSourceUpdateAutoSelectsMatchingDirectoryAndRejectsMissingDirectory() {
        var source = githubFetchSource();
        skill.setStatus("ACTIVE");
        when(creationSource.updating(skill)).thenReturn(true);
        when(creationSource.source(skill))
                .thenReturn(
                        new SkillSourceDTO(
                                1,
                                "GITHUB",
                                "https://github.com/a/b",
                                "99",
                                "main",
                                "BRANCH",
                                "a".repeat(40),
                                "two"));
        SkillExecutionClaim claim = service.claim(50L);

        var missing =
                assertThrows(
                        com.yonagi.verse.modules.skillhub.domain.port.SkillGithubSourceException.class,
                        () ->
                                service.fetched(
                                        claim,
                                        "archive",
                                        "a".repeat(64),
                                        10L,
                                        "tree",
                                        "b".repeat(64),
                                        "c".repeat(64),
                                        List.of(
                                                githubCandidate("one", true),
                                                githubCandidate("two", false))));
        assertEquals("SKILL_DIRECTORY_UNAVAILABLE", missing.code());
        assertNull(source.getSelectedCandidateId());

        assertTrue(
                service.fetched(
                        claim,
                        "archive",
                        "a".repeat(64),
                        10L,
                        "tree",
                        "b".repeat(64),
                        "c".repeat(64),
                        List.of(githubCandidate("one", true), githubCandidate("two", true))));
        assertEquals("two", source.getSelectedCandidateId());
        assertEquals("RUNNING", task.getStatus());
        assertEquals("FETCH", task.getPhase());
    }

    @Test
    void fixedSourceUpdateCompletionAllowsMultiCandidateRepoAndValidatesPhaseAndCandidate() {
        task.setSourceType("GITHUB");
        task.setPhase("FETCH");
        task.setQueueDeadline(SkillTestFixture.now().plusMinutes(10));
        skill.setStatus("ACTIVE");
        when(creationSource.updating(skill)).thenReturn(true);
        SkillGithubSnapshotCodec codec = new SkillGithubSnapshotCodec(objectMapper);
        var source = new com.yonagi.verse.modules.skillhub.infra.entity.SkillGithubSourceDO();
        source.setJobId(50L);
        source.setFetchedAt(SkillTestFixture.now());
        source.setSelectedCandidateId("two");
        var fixed =
                new SkillSourceDTO(
                        1,
                        "GITHUB",
                        "https://github.com/a/b",
                        "99",
                        "main",
                        "BRANCH",
                        "a".repeat(40),
                        "two");
        source.setConfirmedSourceJson(
                codec.encode(new SkillGithubSourceOptionDTO("option", fixed, "b".repeat(40)), 8192));
        source.setCandidatesJson(
                codec.encode(
                        List.of(githubCandidate("one", true), githubCandidate("two", true)),
                        256 * 1024));
        when(githubSources.selectById(50L)).thenReturn(source);

        SkillExecutionClaim claim = service.claim(50L);
        service.complete(claim, report(), "skillhub/v1/artifact/50/update.zip");
        ArgumentCaptor<SkillArtifactDO> artifact = ArgumentCaptor.forClass(SkillArtifactDO.class);
        verify(artifacts).insert(artifact.capture());
        SkillSourceDTO saved = codec.source("GITHUB", artifact.getValue().getSourceJson());
        assertEquals(2, saved.schemaVersion());
        assertNotNull(saved.fetchedAt());
        assertEquals("two", saved.directory());

        // Non-updating FETCH with multiple candidates, wrong phase, or unselectable candidate rejected
        when(creationSource.updating(skill)).thenReturn(false);
        task.setStatus("QUEUED");
        task.setPhase("FETCH");
        task.setProcessingDeadline(SkillTestFixture.now().plusMinutes(5));
        SkillExecutionClaim nonUpdating = service.claim(50L);
        assertThrows(
                ClientException.class,
                () -> service.complete(nonUpdating, report(), "skillhub/v1/artifact/50/bad.zip"));

        task.setPhase("RESOLVE");
        assertThrows(
                ClientException.class,
                () -> service.complete(nonUpdating, report(), "skillhub/v1/artifact/50/bad2.zip"));
    }

    @Test
    void claimCancelsStaleSupersededOrDisabledSkillAndReportsGithubTimeout() {
        draft.setLatestJobId(999L);
        assertNull(service.claim(50L));
        assertEquals("CANCELLED", task.getStatus());

        draft.setLatestJobId(50L);
        draft.setStatus("SUBMITTED");
        task.setStatus("QUEUED");
        assertNull(service.claim(50L));
        assertEquals("CANCELLED", task.getStatus());

        draft.setStatus("EDITING");
        skill.setStatus("OWNER_UNPUBLISHED");
        task.setStatus("QUEUED");
        assertNull(service.claim(50L));
        assertEquals("CANCELLED", task.getStatus());

        skill.setStatus("ACTIVE");
        task.setSourceType("GITHUB");
        task.setPhase("FETCH");
        task.setStatus("QUEUED");
        task.setProcessingDeadline(SkillTestFixture.now().minusSeconds(1));
        assertNull(service.claim(50L));
        assertEquals("FAILED", task.getStatus());
        assertEquals("SOURCE_TIMEOUT", task.getErrorCode());
    }

    private SkillValidationReport report() {
        return new SkillValidationReport(
                "a".repeat(64),
                true,
                null,
                null,
                "test-skill",
                "说明",
                "# 测试",
                new byte[] {1, 2, 3},
                "b".repeat(64),
                "c".repeat(64),
                10L,
                List.of(new SkillValidatedFile("SKILL.md", "d".repeat(64), 10L)));
    }
}
