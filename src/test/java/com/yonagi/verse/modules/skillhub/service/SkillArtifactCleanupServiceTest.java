package com.yonagi.verse.modules.skillhub.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactFileDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDraftDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillImportTaskDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactFileMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillCleanupMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillDraftMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillImportTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证清理决策与状态，不用Mock证明数据库行锁或物理删除正确。 */
class SkillArtifactCleanupServiceTest {
    private final SkillArtifactMapper artifacts = mock(SkillArtifactMapper.class);
    private final SkillArtifactFileMapper files = mock(SkillArtifactFileMapper.class);
    private final SkillImportTaskMapper tasks = mock(SkillImportTaskMapper.class);
    private final SkillCleanupMapper cleanup = mock(SkillCleanupMapper.class);
    private final SkillDraftMapper drafts = mock(SkillDraftMapper.class);
    private final SkillArtifactCleanupService service =
            new SkillArtifactCleanupService(artifacts, files, tasks, cleanup, drafts);

    @BeforeEach
    void mapping() {
        SkillTestFixture.initializeMapping(SkillArtifactDO.class, SkillArtifactFileDO.class,
                SkillImportTaskDO.class, SkillDraftDO.class);
    }

    @Test
    void referencedDeletedOrMissingArtifactNeverYieldsDeletionKey() {
        assertNull(service.claimArtifact(40L));
        SkillArtifactDO artifact = SkillTestFixture.artifact();
        when(artifacts.selectByIdForUpdate(40L)).thenReturn(artifact);
        when(cleanup.selectArtifactReferenced(40L)).thenReturn(true);
        assertNull(service.claimArtifact(40L));
        artifact.setStatus("DELETED");
        assertNull(service.claimArtifact(40L));
        verify(artifacts, never()).update(any(), any());
    }

    @Test
    void deletionKeyRequiresSuccessfulTransitionAndMetadataErasureRequiresAcknowledgement() {
        SkillArtifactDO artifact = SkillTestFixture.artifact();
        when(artifacts.selectByIdForUpdate(40L)).thenReturn(artifact);
        when(artifacts.update(any(), any())).thenReturn(0, 1, 0, 1);
        assertNull(service.claimArtifact(40L));
        assertEquals(artifact.getArchiveKey(), service.claimArtifact(40L));
        service.artifactDeleted(40L, artifact.getArchiveKey());
        verify(files, never()).delete(any());
        service.artifactDeleted(40L, artifact.getArchiveKey());
        verify(files).delete(any());
    }

    @Test
    void activeImportSourceCannotBeDeletedWhileCancelledSourceCan() {
        assertNull(service.sourceKey(50L));
        SkillImportTaskDO task = SkillTestFixture.task();
        task.setSourceKey("private/source.zip");
        task.setStatus("RUNNING");
        when(tasks.selectByIdForUpdate(50L)).thenReturn(task);
        assertNull(service.sourceKey(50L));
        task.setStatus("UPLOADING");
        assertNull(service.sourceKey(50L));
        task.setStatus("CANCELLED");
        assertEquals("private/source.zip", service.sourceKey(50L));
        task.setStatus("WAITING_UPLOAD");
        assertEquals("private/source.zip", service.sourceKey(50L));
    }

    @Test
    void onlyStaleEditableDraftExpiresAndAdvancesRevision() {
        SkillDraftDO draft = SkillTestFixture.draft();
        when(drafts.selectById(30L)).thenReturn(draft);
        when(drafts.selectByIdForUpdate(30L)).thenReturn(draft);
        service.expireDraft(30L);
        assertEquals("EDITING", draft.getStatus());
        draft.setUpdateTime(SkillTestFixture.now().minusDays(31));
        draft.setStatus("SUBMITTED");
        service.expireDraft(30L);
        assertEquals("SUBMITTED", draft.getStatus());
        verify(drafts, never()).updateById(any());
        draft.setStatus("READY");
        service.expireDraft(30L);
        assertEquals("EXPIRED", draft.getStatus());
        assertEquals(3L, draft.getRevision());
        verify(drafts).updateById(draft);
    }

    @Test
    void concurrentlyRemovedDraftDoesNotCreateFalseExpiry() {
        service.expireDraft(30L);
        when(drafts.selectById(30L)).thenReturn(SkillTestFixture.draft());
        service.expireDraft(30L);
        verify(drafts, never()).updateById(any());
        verify(tasks, never()).update(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void eraseClosedDraftsScrubsAllPreparationFieldsOnlyForCancelledOrExpiredDrafts() {
        service.eraseClosedDrafts(1L);
        ArgumentCaptor<LambdaUpdateWrapper<SkillDraftDO>> captor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(drafts).update(isNull(), captor.capture());
        LambdaUpdateWrapper<SkillDraftDO> wrapper = captor.getValue();
        String sqlSet = wrapper.getSqlSet();
        assertTrue(sqlSet.contains("metadata_json="));
        assertTrue(sqlSet.contains("version_label="));
        assertTrue(sqlSet.contains("artifact_id="));
        assertTrue(sqlSet.contains("release_notes="));
        assertTrue(sqlSet.contains("source_version_id="));
        assertTrue(sqlSet.contains("base_skill_revision="));
        String segment = wrapper.getSqlSegment();
        assertTrue(segment.contains("LIMIT 500"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(1L));
        assertTrue(wrapper.getParamNameValuePairs().containsValue("CANCELLED"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue("EXPIRED"));
    }
}
