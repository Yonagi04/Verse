package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;

import com.yonagi.verse.common.cache.QueryCached;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.llm.domain.LlmAuditErrorCodeEnum;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.modules.llm.infra.entity.LlmAuditLogDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmAuditLogMapper;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditDetailRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmAuditListRespDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * LLM 调用审计查询实现 — 列表按租户 + 角色隔离分页，详情回源 S3 取完整内容。
 *
 * @author Yonagi
 */
@Slf4j
@Service
public class LlmAuditService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final TenantAccessPort tenantAccess;
    private final LlmAuditAccessPolicy auditAccess;
    private final LlmAuditLogMapper llmAuditLogMapper;
    private final UserDirectoryPort userDirectory;
    private final S3Client s3Client;

    @Autowired
    public LlmAuditService(TenantAccessPort tenantAccess, LlmAuditAccessPolicy auditAccess,
                           LlmAuditLogMapper llmAuditLogMapper, UserDirectoryPort userDirectory,
                           S3Client s3Client) {
        this.tenantAccess = tenantAccess;
        this.auditAccess = auditAccess;
        this.llmAuditLogMapper = llmAuditLogMapper;
        this.userDirectory = userDirectory;
        this.s3Client = s3Client;
    }

    /** 兼容既有四参单测构造器。 */
    public LlmAuditService(TenantAccessPort tenantAccess, LlmAuditLogMapper llmAuditLogMapper,
                           UserDirectoryPort userDirectory, S3Client s3Client) {
        this(tenantAccess, new LlmAuditAccessPolicy(tenantAccess), llmAuditLogMapper, userDirectory, s3Client);
    }

    @Value("${verse.s3.bucket}")
    private String bucket;

    @QueryCached(name = "LlmAuditServiceImpl.listAudit", keyPrefix = LLM_AUDIT_LIST_KEY, seconds = MINUTES_30, access = LlmAuditAccessPolicy.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_llm_audit_log"})
    public LlmAuditListRespDTO listAudit(UserContext ctx, Long tenantId, Integer pageNum, Integer pageSize, Long userId) {
        PaginationPolicy.validate(pageNum, pageSize);
        TenantSnapshot tenant = auditAccess.requireAuditReadable(ctx, tenantId);
        boolean isAdmin = isAdmin(ctx);
        Date cutoff = cutoffDate(tenant.entitlement().auditRetentionDays());

        LambdaQueryWrapper<LlmAuditLogDO> wrapper = Wrappers.lambdaQuery(LlmAuditLogDO.class)
                .eq(LlmAuditLogDO::getTenantId, tenantId)
                .ge(LlmAuditLogDO::getCreateTime, cutoff);
        if (!isAdmin) {
            // MEMBER 强制只能查自己，忽略 userId 入参
            wrapper.eq(LlmAuditLogDO::getUserId, ctx.getUserId());
        } else if (userId != null) {
            // ADMIN/SUPER_ADMIN 可选按用户筛选
            wrapper.eq(LlmAuditLogDO::getUserId, userId);
        }
        wrapper.orderByDesc(LlmAuditLogDO::getCreateTime);

        Page<LlmAuditLogDO> page = llmAuditLogMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        Map<Long, String> usernameMap = loadUsernames(page.getRecords());

        List<LlmAuditListRespDTO.LlmAuditInfo> infos = page.getRecords().stream()
                .map(log -> new LlmAuditListRespDTO.LlmAuditInfo()
                        .setId(log.getId())
                        .setRequestId(log.getRequestId())
                        .setUserId(log.getUserId())
                        .setUsername(usernameMap.get(log.getUserId()))
                        .setModel(log.getModel())
                        .setPromptPreview("PLAYGROUND".equals(log.getSource()) ? null : log.getPromptPreview())
                        .setResponsePreview("PLAYGROUND".equals(log.getSource()) ? null : log.getResponsePreview())
                        .setPromptTokens(log.getPromptTokens())
                        .setCompletionTokens(log.getCompletionTokens())
                        .setTotalTokens(log.getTotalTokens())
                        .setLatencyMs(log.getLatencyMs())
                        .setStatus(log.getStatus())
                        .setErrorCode(log.getErrorCode())
                        .setCreateTime(log.getCreateTime()))
                .toList();

        return new LlmAuditListRespDTO()
                .setAuditList(infos)
                .setTotal(page.getTotal())
                .setTotalPages(page.getPages())
                .setPage(pageNum)
                .setPageSize(pageSize);
    }

    @QueryCached(name = "LlmAuditServiceImpl.getAuditDetail", keyPrefix = LLM_AUDIT_INFO_KEY, seconds = HOURS_24, access = LlmAuditAccessPolicy.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_llm_audit_log"})
    public LlmAuditDetailRespDTO getAuditDetail(UserContext ctx, Long tenantId, Long auditId) {
        TenantSnapshot tenant = auditAccess.requireAuditReadable(ctx, tenantId);
        boolean isAdmin = isAdmin(ctx);
        Date cutoff = cutoffDate(tenant.entitlement().auditRetentionDays());

        LambdaQueryWrapper<LlmAuditLogDO> wrapper = Wrappers.lambdaQuery(LlmAuditLogDO.class)
                .eq(LlmAuditLogDO::getId, auditId)
                .eq(LlmAuditLogDO::getTenantId, tenantId)
                .ge(LlmAuditLogDO::getCreateTime, cutoff);
        if (!isAdmin) {
            // MEMBER 只能取自己名下的记录，取不到时统一返回「记录不存在」，不暴露存在性
            wrapper.eq(LlmAuditLogDO::getUserId, ctx.getUserId());
        }
        LlmAuditLogDO log = llmAuditLogMapper.selectOne(wrapper);
        if (log == null) {
            throw new ClientException(LlmAuditErrorCodeEnum.AUDIT_LOG_NOT_FOUND);
        }

        LlmAuditDetailRespDTO dto = new LlmAuditDetailRespDTO();
        dto.setId(log.getId());
        dto.setRequestId(log.getRequestId());
        dto.setUserId(log.getUserId());
        dto.setUsername(resolveUsername(log.getUserId()));
        dto.setModel(log.getModel());
        boolean privateCall = "PLAYGROUND".equals(log.getSource());
        dto.setPromptPreview(privateCall ? null : log.getPromptPreview());
        dto.setResponsePreview(privateCall ? null : log.getResponsePreview());
        dto.setPromptTokens(log.getPromptTokens());
        dto.setCompletionTokens(log.getCompletionTokens());
        dto.setTotalTokens(log.getTotalTokens());
        dto.setLatencyMs(log.getLatencyMs());
        dto.setStatus(log.getStatus());
        dto.setErrorCode(log.getErrorCode());
        dto.setCreateTime(log.getCreateTime());
        dto.setPrompt(privateCall ? null : readContent(log.getPromptObjectKey()));
        dto.setResponse(privateCall ? null : readContent(log.getResponseObjectKey()));
        return dto;
    }

    private Map<Long, String> loadUsernames(List<LlmAuditLogDO> records) {
        Set<Long> userIds = records.stream()
                .map(LlmAuditLogDO::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return userDirectory.findUsersByIds(userIds).values().stream()
                .collect(Collectors.toMap(UserDirectoryPort.UserProfileView::userId,
                        UserDirectoryPort.UserProfileView::username, (a, b) -> a));
    }

    private String resolveUsername(Long userId) {
        if (userId == null) {
            return null;
        }
        return userDirectory.findUser(userId).map(UserDirectoryPort.UserProfileView::username).orElse(null);
    }

    /**
     * 从 S3 读取完整内容；objectKey 缺失返回 null，读取失败抛服务端错误。
     */
    private String readContent(String objectKey) {
        if (!StringUtils.hasText(objectKey)) {
            return null;
        }
        try {
            return s3Client.getObjectAsBytes(GetObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .build())
                    .asUtf8String();
        } catch (Exception e) {
            log.error("[llm-audit] 读取 S3 失败: key={}", objectKey, e);
            throw new ServerException(LlmAuditErrorCodeEnum.AUDIT_S3_READ_FAILED);
        }
    }

    private void validateMembership(UserContext ctx, Long tenantId) {
        tenantAccess.requireContext(ctx, tenantId);
    }

    private Date cutoffDate(int retentionDays) {
        LocalDateTime cutoff = LocalDateTime.now(SHANGHAI).minusDays(Math.max(0, retentionDays));
        return Date.from(cutoff.atZone(SHANGHAI).toInstant());
    }

    private boolean isAdmin(UserContext ctx) {
        String role = ctx.getRole();
        if (role == null) {
            return false;
        }
        return RoleEnum.valueOf(role).isAdmin();
    }
}
