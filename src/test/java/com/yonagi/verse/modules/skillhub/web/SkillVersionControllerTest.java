package com.yonagi.verse.modules.skillhub.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.skillhub.domain.SkillErrorCodeEnum;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionPublishReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillWorkspaceOpenReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillWorkspaceSaveReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillFileComparisonRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillFileContentRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillFilesRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillImportTaskRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillPublicationResultRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionChangesRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionPageRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionPreviewRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionReceiptRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillVersionRespDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillWorkspaceRespDTO;
import com.yonagi.verse.modules.skillhub.service.SkillGithubImportService;
import com.yonagi.verse.modules.skillhub.service.SkillVersionFileService;
import com.yonagi.verse.modules.skillhub.service.SkillVersionPublicationService;
import com.yonagi.verse.modules.skillhub.service.SkillVersionQueryService;
import com.yonagi.verse.modules.skillhub.service.SkillVersionWorkspaceService;
import com.yonagi.verse.modules.skillhub.domain.port.SkillPublicQueryRateLimiter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** HTTP形状、可信身份接入与错误映射，不替代Service的所有权测试。 */
class SkillVersionControllerTest {
    private final SkillVersionQueryService history = mock(SkillVersionQueryService.class);
    private final SkillVersionPublicationService publication =
            mock(SkillVersionPublicationService.class);
    private final SkillVersionWorkspaceService workspace = mock(SkillVersionWorkspaceService.class);
    private final SkillGithubImportService github = mock(SkillGithubImportService.class);
    private final SkillVersionFileService files = mock(SkillVersionFileService.class);
    private final SkillPublicQueryRateLimiter limiter = mock(SkillPublicQueryRateLimiter.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new SkillVersionController(history, publication, files, limiter),
                                new SkillVersionWorkspaceController(
                                        workspace, github, files, limiter))
                        .setControllerAdvice(
                                new SkillExceptionAdvice(),
                                new SkillRequestBodyAdvice(new ObjectMapper()))
                        .build();
        UserContext context = new UserContext();
        context.setUserId(1L);
        UserContextHolder.set(context);
    }

    @AfterEach
    void clear() {
        UserContextHolder.clear();
    }

    @Test
    void privateTimelineUsesResultAndNoStoreAndStringSequence() throws Exception {
        when(history.timeline(1L, 20L, 1, 20, null))
                .thenReturn(new SkillVersionPageRespDTO(1, 20, 0L, "9007199254740993", List.of()));
        mvc.perform(get("/api/v1/skills/20/versions"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.headSequence").value("9007199254740993"));
    }

    @Test
    void updateCannotAcceptBasicInformationOrSourceConfiguration() throws Exception {
        for (String json :
                List.of(
                        "{\"revision\":\"2\",\"releaseNotes\":\"说明\",\"name\":\"改名\"}",
                        "{\"revision\":\"2\",\"releaseNotes\":\"说明\",\"repositoryUrl\":\"https://github.com/evil/repo\"}")) {
            mvc.perform(
                            put("/api/v1/skills/20/workspace")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(json))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(workspace);
    }

    @Test
    void receiptUnconfirmedIsExplicitAndPrivateDenialDoesNotRevealVersion() throws Exception {
        when(publication.result(1L, 20L, "key"))
                .thenReturn(new SkillPublicationResultRespDTO("UNCONFIRMED", null));
        mvc.perform(get("/api/v1/skills/20/publication-results/key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNCONFIRMED"));
        when(history.detail(1L, 20L, 70L))
                .thenThrow(new ClientException(SkillErrorCodeEnum.NOT_ACCESSIBLE));
        mvc.perform(get("/api/v1/skills/20/versions/70"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("A001702"));
    }

    @Test
    void missingIdentityAndMalformedPublicationCannotInvokeApplicationUseCase() throws Exception {
        mvc.perform(
                        post("/api/v1/skills/20/versions")
                                .header("Idempotency-Key", "key")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"workspaceRevision\":-1,\"expectedSkillRevision\":0,\"type\":\"RELEASE\",\"confirmationDigest\":\"bad\"}"))
                .andExpect(status().isBadRequest());
        UserContextHolder.clear();
        mvc.perform(get("/api/v1/skills/20/versions")).andExpect(status().isNotFound());
        verifyNoInteractions(publication, history);
    }

    @Test
    void versionEndpointsForwardTrustedActorAndRejectApiKeyOrMissingUserId() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        when(history.detail(1L, 20L, 70L))
                .thenReturn(
                        new SkillVersionRespDTO(
                                "70",
                                "RELEASE",
                                "v1",
                                "1",
                                "AVAILABLE",
                                now,
                                "notes",
                                null,
                                null,
                                true,
                                false,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "READY",
                                1,
                                0,
                                0,
                                true));
        mvc.perform(get("/api/v1/skills/20/versions/70"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.data.version").value("v1"));

        SkillVersionPublishReqDTO publishReq =
                new SkillVersionPublishReqDTO(2L, 1L, "RELEASE", "a".repeat(64));
        when(publication.publish(1L, 20L, publishReq, "key-1"))
                .thenReturn(
                        new SkillVersionReceiptRespDTO(
                                "20", "71", "RELEASE", "v2", "2", now, null, "60", "80"));
        mvc.perform(
                        post("/api/v1/skills/20/versions")
                                .header("Idempotency-Key", "key-1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"workspaceRevision\":2,\"expectedSkillRevision\":1,"
                                                + "\"type\":\"RELEASE\",\"confirmationDigest\":\""
                                                + "a".repeat(64)
                                                + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value("71"));

        when(files.files(1L, 20L, 70L, null, null))
                .thenReturn(new SkillFilesRespDTO("70", "root", 65536, List.of()));
        mvc.perform(get("/api/v1/skills/20/versions/70/history-files"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionId").value("70"));

        when(files.content(1L, 20L, 70L, null, null, "SKILL.md"))
                .thenReturn(
                        new SkillFileContentRespDTO(
                                "70", "SKILL.md", 4L, "a", "MARKDOWN", "markdown", "READY", "body"));
        mvc.perform(get("/api/v1/skills/20/versions/70/history-files/content").param("path", "SKILL.md"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").value("body"));

        when(files.changes(1L, 20L, 70L, null, null))
                .thenReturn(new SkillVersionChangesRespDTO("69", "v1", "70", List.of()));
        mvc.perform(get("/api/v1/skills/20/versions/70/changes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseVersion").value("v1"));

        when(files.comparison(1L, 20L, 70L, null, null, "SKILL.md"))
                .thenReturn(new SkillFileComparisonRespDTO("69", "70", "MODIFIED", null, null));
        mvc.perform(get("/api/v1/skills/20/versions/70/comparison").param("path", "SKILL.md"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changeType").value("MODIFIED"));

        UserContext apiKey = new UserContext().setUserId(1L).setApiKeyId(99L);
        UserContextHolder.set(apiKey);
        mvc.perform(get("/api/v1/skills/20/versions")).andExpect(status().isNotFound());
        UserContextHolder.set(new UserContext());
        mvc.perform(get("/api/v1/skills/20/versions")).andExpect(status().isNotFound());
    }

    @Test
    void workspaceEndpointsEnforceNoStoreRateLimitingAndIdentityContracts() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        SkillWorkspaceRespDTO workspaceDto =
                new SkillWorkspaceRespDTO(
                        "20",
                        "30",
                        "test-skill",
                        "ACTIVE",
                        "1",
                        "1",
                        "2",
                        "READY",
                        null,
                        "40",
                        "a".repeat(64),
                        null,
                        "说明",
                        null,
                        null,
                        null,
                        "v1",
                        now,
                        "v2",
                        null,
                        null,
                        false);
        when(workspace.get(1L, 20L)).thenReturn(workspaceDto);
        mvc.perform(get("/api/v1/skills/20/workspace"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.data.draftId").value("30"));
        verify(limiter).check(anyString());

        reset(limiter);
        SkillWorkspaceOpenReqDTO openReq = new SkillWorkspaceOpenReqDTO("NEW_CONTENT", 1L);
        when(workspace.open(1L, 20L, openReq, "open-key")).thenReturn(workspaceDto);
        mvc.perform(
                        post("/api/v1/skills/20/workspace")
                                .header("Idempotency-Key", "open-key")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mode\":\"NEW_CONTENT\",\"expectedSkillRevision\":1}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.data.skillId").value("20"));
        verify(limiter, never()).check(anyString());

        SkillWorkspaceSaveReqDTO saveReq = new SkillWorkspaceSaveReqDTO(2L, "更新说明");
        when(workspace.save(1L, 20L, saveReq)).thenReturn(workspaceDto);
        mvc.perform(
                        put("/api/v1/skills/20/workspace")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"revision\":2,\"releaseNotes\":\"更新说明\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revision").value("2"));

        when(github.createUpdate(1L, 20L, 2L, "gh-key"))
                .thenReturn(
                        new SkillImportTaskRespDTO(
                                "50", "30", "QUEUED", 3L, null, null, 0, now));
        mvc.perform(
                        post("/api/v1/skills/20/workspace/github-imports")
                                .header("Idempotency-Key", "gh-key")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"revision\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value("50"));

        when(workspace.preview(1L, 20L, "RELEASE"))
                .thenReturn(
                        new SkillVersionPreviewRespDTO(
                                "RELEASE",
                                "v2",
                                "2",
                                "1",
                                "d".repeat(64),
                                "70",
                                "v1",
                                1,
                                0,
                                0,
                                1,
                                "a".repeat(64),
                                null,
                                null,
                                "v1",
                                "说明"));
        mvc.perform(get("/api/v1/skills/20/workspace/publication-preview").param("type", "RELEASE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value("v2"));

        when(files.files(1L, 20L, null, 2L, "RELEASE"))
                .thenReturn(new SkillFilesRespDTO(null, "root", 65536, List.of()));
        mvc.perform(
                        get("/api/v1/skills/20/workspace/files")
                                .param("revision", "2")
                                .param("type", "RELEASE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rootName").value("root"));

        when(files.content(1L, 20L, null, 2L, "RELEASE", "SKILL.md"))
                .thenReturn(
                        new SkillFileContentRespDTO(
                                null, "SKILL.md", 3L, "a", "MARKDOWN", "markdown", "READY", "txt"));
        mvc.perform(
                        get("/api/v1/skills/20/workspace/files/content")
                                .param("revision", "2")
                                .param("type", "RELEASE")
                                .param("path", "SKILL.md"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").value("txt"));

        when(files.changes(1L, 20L, null, 2L, "RELEASE"))
                .thenReturn(new SkillVersionChangesRespDTO("70", "v1", null, List.of()));
        mvc.perform(
                        get("/api/v1/skills/20/workspace/changes")
                                .param("revision", "2")
                                .param("type", "RELEASE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseVersionId").value("70"));

        when(files.comparison(1L, 20L, null, 2L, "RELEASE", "SKILL.md"))
                .thenReturn(new SkillFileComparisonRespDTO("70", null, "ADDED", null, null));
        mvc.perform(
                        get("/api/v1/skills/20/workspace/comparison")
                                .param("revision", "2")
                                .param("type", "RELEASE")
                                .param("path", "SKILL.md"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.changeType").value("ADDED"));

        reset(workspace);
        UserContextHolder.clear();
        mvc.perform(get("/api/v1/skills/20/workspace")).andExpect(status().isNotFound());
        UserContextHolder.set(new UserContext());
        mvc.perform(get("/api/v1/skills/20/workspace")).andExpect(status().isNotFound());
        UserContextHolder.set(new UserContext().setUserId(1L).setApiKeyId(88L));
        mvc.perform(get("/api/v1/skills/20/workspace")).andExpect(status().isNotFound());
        verifyNoInteractions(workspace);
    }
}
