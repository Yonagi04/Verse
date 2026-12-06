package com.yonagi.verse.modules.skillhub.service;

import com.yonagi.verse.modules.skillhub.domain.SkillPackageLimitConstant;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillVersionDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillVersionMapper;
import com.yonagi.verse.modules.skillhub.domain.SkillArtifactStatusEnum;
import com.yonagi.verse.modules.skillhub.domain.SkillDraftStatusEnum;
import com.yonagi.verse.modules.skillhub.domain.SkillErrorCodeEnum;
import com.yonagi.verse.modules.skillhub.domain.SkillStatusEnum;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillArtifactDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillDraftDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillArtifactMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillSubmissionDO;
import com.yonagi.verse.modules.skillhub.infra.entity.SkillApprovalDO;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillSubmissionMapper;
import com.yonagi.verse.modules.skillhub.infra.mapper.SkillApprovalMapper;
import com.yonagi.verse.modules.skillhub.web.dto.SkillPublicationMetadataDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillDraftSubmitReqDTO;
import com.yonagi.verse.modules.skillhub.web.dto.SkillPublicationRespDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;

/** 提交用例：先恢复原回执，再检查草稿，审批及发布共同提交。 */
@Service
@RequiredArgsConstructor
public class SkillPublicationService {
    private static final String SUBMIT_COMMAND = "SUBMIT_DRAFT";
    private final SkillAccessPolicy accessPolicy;
    private final SkillArtifactMapper artifactMapper;
    private final SkillPublicationPolicy publicationPolicy;
    private final SkillPublicationSnapshotCodec snapshotCodec;
    private final SkillIdempotencyService idempotencyService;
    private final SkillPublicationWriter publicationWriter;
    private final SkillSubmissionMapper submissionMapper;
    private final SkillApprovalMapper approvalMapper;
    private final SkillVersionMapper versionMapper;

    /**
     * @param userId 可信账号
     * @param submissionId 本人提交回执
     * @return 审批事实及当前公开状态，刷新或响应丢失后可恢复
     */
    public SkillPublicationRespDTO get(Long userId, Long submissionId) {
        SkillSubmissionDO submission = submissionMapper.selectOne(Wrappers.lambdaQuery(SkillSubmissionDO.class)
                .eq(SkillSubmissionDO::getSubmissionId, submissionId).eq(SkillSubmissionDO::getSubmittedBy, userId));
        if (submission == null) {
            throw new ClientException(SkillErrorCodeEnum.NOT_ACCESSIBLE);
        }
        SkillOwnedDraft owned = accessPolicy.readDraft(userId, submission.getDraftId());
        SkillApprovalDO approval = approvalMapper.selectOne(Wrappers.lambdaQuery(SkillApprovalDO.class)
                .eq(SkillApprovalDO::getSubmissionId, submissionId));
        if (approval == null) {
            throw new ServerException(SkillErrorCodeEnum.UNAVAILABLE);
        }
        return new SkillPublicationRespDTO(submission.getSkillId().toString(), submissionId.toString(),
                approval.getApprovalId().toString(), submission.getVersionId().toString(), approval.getStatus(),
                approval.getDecisionSource(), SkillStatusEnum.ACTIVE.name().equals(owned.skill().getStatus())
                ? "PUBLISHED" : owned.skill().getStatus(), owned.publisher().getHandle(), owned.skill().getSlug());
    }

    /**
     * @param userId 可信会话账号
     * @param draftId 本人READY草稿
     * @param input 用户确认的修订号
     * @param key 结果未知时继续复用的UUID幂等键
     * @return 已提交原事务的发布回执；失败不留下通过审批的孤立版本
     */
    @Transactional(rollbackFor = Exception.class)
    public SkillPublicationRespDTO submit(Long userId, Long draftId, SkillDraftSubmitReqDTO input, String key) {
        if (input == null || input.revision() == null || input.revision() < 0) {
            throw new ClientException(SkillErrorCodeEnum.INVALID_INPUT);
        }
        SkillOwnedDraft owned = accessPolicy.lockDraft(userId, draftId);
        String normalizedKey = SkillIdempotencyService.normalizeKey(key);
        String commandHash = snapshotCodec.initialCommandHash(draftId, input.revision());
        SkillVersionDO committed = versionMapper.selectOne(
                Wrappers.lambdaQuery(SkillVersionDO.class)
                        .eq(SkillVersionDO::getPublishedBy, userId)
                        .eq(SkillVersionDO::getPublishKey, normalizedKey)
                        .last("FOR UPDATE"));
        if (committed != null) {
            if (!owned.skill().getSkillId().equals(committed.getSkillId())
                    || !commandHash.equals(committed.getPublishRequestHash())) {
                throw new ClientException(SkillErrorCodeEnum.IDEMPOTENCY_CONFLICT);
            }
            SkillApprovalDO approval = approvalMapper.selectOne(Wrappers.lambdaQuery(SkillApprovalDO.class)
                    .eq(SkillApprovalDO::getSubmissionId, committed.getApprovedSubmissionId()));
            if (approval == null) {
                throw new ServerException(SkillErrorCodeEnum.UNAVAILABLE);
            }
            return new SkillPublicationRespDTO(committed.getSkillId().toString(), committed.getApprovedSubmissionId().toString(),
                    approval.getApprovalId().toString(), committed.getVersionId().toString(), approval.getStatus(),
                    approval.getDecisionSource(), "PUBLISHED", owned.publisher().getHandle(), owned.skill().getSlug());
        }
        List<Long> request = List.of(draftId, input.revision());
        SkillPublicationRespDTO replay = idempotencyService.replay(userId, SUBMIT_COMMAND, key, request,
                SkillPublicationRespDTO.class);
        if (replay != null) {
            return replay;
        }
        SkillDraftDO draft = owned.draft();
        if (!SkillDraftStatusEnum.READY.name().equals(draft.getStatus()) || draft.getArtifactId() == null
                || !input.revision().equals(draft.getRevision()) || draft.getMetadataJson() == null
                || !SkillStatusEnum.DRAFT.name().equals(owned.skill().getStatus())) {
            throw new ClientException(SkillErrorCodeEnum.CONFLICT);
        }
        SkillArtifactDO artifact = artifactMapper.selectByIdForUpdate(draft.getArtifactId());
        if (artifact == null || !userId.equals(artifact.getOwnerUserId())
                || !SkillArtifactStatusEnum.READY.name().equals(artifact.getStatus())
                || artifact.getArchiveBytes() > SkillPackageLimitConstant.MAX_ARCHIVE_BYTES
                || artifact.getFileCount() > SkillPackageLimitConstant.MAX_FILE_COUNT) {
            throw new ClientException(SkillErrorCodeEnum.PACKAGE_INVALID);
        }
        SkillPublicationMetadataDTO metadata = snapshotCodec.decode(draft.getMetadataJson());
        publicationPolicy.validateSubmission(metadata);
        SkillPublicationRespDTO result = publicationWriter.publish(owned, artifact, metadata, normalizedKey, commandHash);
        idempotencyService.record(userId, SUBMIT_COMMAND, key, request, Long.valueOf(result.submissionId()), result);
        return result;
    }
}
