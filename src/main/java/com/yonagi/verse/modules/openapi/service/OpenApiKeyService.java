package com.yonagi.verse.modules.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.security.UserSecuritySerialized;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.openapi.api.OpenApiErrorCodeEnum;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyExpiryPolicy;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyGenerator;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyRevokeReasonEnum;
import com.yonagi.verse.modules.openapi.domain.OpenApiKeyStatusEnum;
import com.yonagi.verse.modules.openapi.infra.config.OpenApiProperties;
import com.yonagi.verse.modules.openapi.infra.entity.OpenApiKeyDO;
import com.yonagi.verse.modules.openapi.infra.mapper.OpenApiKeyMapper;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyCreateRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyItemRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyPageRespDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameReqDTO;
import com.yonagi.verse.modules.openapi.web.dto.OpenApiKeyRenameRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * OpenAPI 用户级密钥生命周期管理服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenApiKeyService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO_OFFSET_FORMATTER = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final int MAX_LIST_PAGE_SIZE = 50;
    private static final int MAX_KEY_NAME_LENGTH = 64;
    private static final int USER_STATUS_CLOSED = 2;
    private static final int USER_DEL_FLAG_CLOSED = 1;
    private static final String SECURITY_NOTICE =
            "请立即复制并妥善保存此 OpenAPI 密钥。出于安全原因，关闭窗口后将无法再次查看完整明文；如遗失请重新创建并吊销旧密钥。";

    private final OpenApiKeyMapper openApiKeyMapper;
    private final UserDirectoryPort userDirectory;
    private final OpenApiKeyGenerator keyGenerator;
    private final AesUtil aesUtil;
    private final OpenApiProperties properties;
    private Clock clock = Clock.system(SHANGHAI);

    /** 供单元测试注入固定时钟。 */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * 为当前登录用户创建一把新的 OpenAPI 密钥，明文仅在本次返回值中出现一次。
     *
     * @param userId       当前用户业务 ID
     * @param requestParam 创建参数（名称、有效期策略）
     * @return 含一次性明文的密钥响应
     */
    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public OpenApiKeyCreateRespDTO createKey(Long userId, OpenApiKeyCreateReqDTO requestParam) {
        if (requestParam == null) {
            throw new ClientException("请求参数不能为空", BaseErrorCode.CLIENT_ERROR);
        }
        String trimmedName = validateAndTrimName(requestParam.getName());
        OpenApiKeyExpiryPolicy policy = OpenApiKeyExpiryPolicy.fromCode(requestParam.getExpiryPolicy());

        if (userDirectory.lockActiveUserForUpdate(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        int maxActive = properties.getKey().getMaxActivePerUser();
        long activeCount = openApiKeyMapper.countActiveKeysByUser(userId, now);
        if (activeCount >= maxActive) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_LIMIT_EXCEEDED);
        }

        String rawKey = keyGenerator.generate();
        String keyHash = aesUtil.hashForLookup(rawKey);
        String keyPrefix = keyGenerator.extractPrefix(rawKey);
        String keySuffix = keyGenerator.extractSuffix(rawKey);
        LocalDateTime expiresAt = policy.calculateExpiresAt(now);

        OpenApiKeyDO entity = new OpenApiKeyDO();
        entity.setOpenApiKeyId(SnowflakeIdUtil.nextId());
        entity.setUserId(userId);
        entity.setName(trimmedName);
        entity.setKeyHash(keyHash);
        entity.setKeyPrefix(keyPrefix);
        entity.setKeySuffix(keySuffix);
        entity.setExpiryPolicy(policy.name());
        entity.setStatus(OpenApiKeyStatusEnum.STORED_ACTIVE);
        entity.setExpiresAt(expiresAt);
        entity.setCreateTime(now);
        entity.setUpdateTime(now);

        int inserted = openApiKeyMapper.insert(entity);
        if (inserted < 1) {
            log.error("[openapi-key] 创建密钥落库失败: userId={}", userId);
            throw new ServerException(OpenApiErrorCodeEnum.OPENAPI_KEY_CREATE_FAILED);
        }

        log.info("[openapi-key] 密钥已创建: userId={}, keyId={}, keyPrefix={}, expiryPolicy={}",
                userId, entity.getOpenApiKeyId(), keyPrefix, policy.name());

        OpenApiKeyCreateRespDTO resp = new OpenApiKeyCreateRespDTO();
        resp.setOpenApiKeyId(String.valueOf(entity.getOpenApiKeyId()));
        resp.setName(entity.getName());
        resp.setSecretKey(rawKey);
        resp.setMaskedKey(keyGenerator.mask(keyPrefix, keySuffix));
        resp.setExpiryPolicy(policy.name());
        resp.setStatus(OpenApiKeyStatusEnum.ACTIVE.name());
        resp.setExpiresAt(formatTime(expiresAt));
        resp.setCreatedAt(formatTime(now));
        resp.setSecurityNotice(SECURITY_NOTICE);
        return resp;
    }

    /**
     * 分页查询当前用户的 OpenAPI 密钥脱敏元数据（实时读取，不返回明文或哈希）。
     *
     * @param userId       当前用户业务 ID
     * @param pageNum      页码（默认 1）
     * @param pageSize     每页条数（默认 20，上限 50）
     * @param statusFilter 状态筛选：ALL / ACTIVE / EXPIRED / REVOKED
     * @return 分页脱敏密钥列表与活跃配额水位
     */
    public OpenApiKeyPageRespDTO listKeys(Long userId, Integer pageNum, Integer pageSize, String statusFilter) {
        int effectivePage = pageNum == null ? 1 : pageNum;
        int effectiveSize = pageSize == null ? 20 : pageSize;
        PaginationPolicy.validate(effectivePage, effectiveSize, MAX_LIST_PAGE_SIZE, BaseErrorCode.CLIENT_ERROR);

        String normalizedStatus = statusFilter == null || statusFilter.isBlank()
                ? "ALL"
                : statusFilter.trim().toUpperCase(Locale.ROOT);
        LocalDateTime now = LocalDateTime.now(clock);

        LambdaQueryWrapper<OpenApiKeyDO> query = Wrappers.lambdaQuery(OpenApiKeyDO.class)
                .select(OpenApiKeyDO::getOpenApiKeyId,
                        OpenApiKeyDO::getName,
                        OpenApiKeyDO::getKeyPrefix,
                        OpenApiKeyDO::getKeySuffix,
                        OpenApiKeyDO::getExpiryPolicy,
                        OpenApiKeyDO::getStatus,
                        OpenApiKeyDO::getExpiresAt,
                        OpenApiKeyDO::getLastUsedAt,
                        OpenApiKeyDO::getLastUsedIp,
                        OpenApiKeyDO::getRevokedAt,
                        OpenApiKeyDO::getCreateTime)
                .eq(OpenApiKeyDO::getUserId, userId);

        switch (normalizedStatus) {
            case "ALL" -> {
                // 返回用户全部历史与活跃密钥
            }
            case "ACTIVE" -> query.eq(OpenApiKeyDO::getStatus, OpenApiKeyStatusEnum.STORED_ACTIVE)
                    .and(w -> w.isNull(OpenApiKeyDO::getExpiresAt).or().gt(OpenApiKeyDO::getExpiresAt, now));
            case "EXPIRED" -> query.eq(OpenApiKeyDO::getStatus, OpenApiKeyStatusEnum.STORED_ACTIVE)
                    .isNotNull(OpenApiKeyDO::getExpiresAt)
                    .le(OpenApiKeyDO::getExpiresAt, now);
            case "REVOKED" -> query.eq(OpenApiKeyDO::getStatus, OpenApiKeyStatusEnum.STORED_REVOKED);
            default -> throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_STATUS_FILTER_INVALID);
        }

        query.orderByDesc(OpenApiKeyDO::getCreateTime).orderByDesc(OpenApiKeyDO::getId);

        Page<OpenApiKeyDO> pageResult = openApiKeyMapper.selectPage(new Page<>(effectivePage, effectiveSize), query);
        List<OpenApiKeyItemRespDTO> items = pageResult.getRecords().stream()
                .map(row -> toItemDto(row, now))
                .toList();

        long activeCount = openApiKeyMapper.countActiveKeysByUser(userId, now);
        OpenApiKeyPageRespDTO resp = new OpenApiKeyPageRespDTO();
        resp.setItems(items);
        resp.setTotal(pageResult.getTotal());
        resp.setTotalPages(pageResult.getPages());
        resp.setPage(effectivePage);
        resp.setPageSize(effectiveSize);
        resp.setActiveCount(activeCount);
        resp.setMaxActiveLimit(properties.getKey().getMaxActivePerUser());
        return resp;
    }

    /**
     * 修改当前用户有效 OpenAPI 密钥的名称（禁止修改已过期或已吊销密钥）。
     *
     * @param userId       当前用户业务 ID
     * @param openApiKeyId OpenAPI Key 业务 ID
     * @param requestParam 新名称参数
     * @return 更新后的密钥摘要
     */
    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class)
    public OpenApiKeyRenameRespDTO renameKey(Long userId, Long openApiKeyId, OpenApiKeyRenameReqDTO requestParam) {
        if (requestParam == null) {
            throw new ClientException("请求参数不能为空", BaseErrorCode.CLIENT_ERROR);
        }
        String trimmedName = validateAndTrimName(requestParam.getName());

        OpenApiKeyDO owned = openApiKeyMapper.selectOwnedKey(openApiKeyId, userId);
        if (owned == null) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        OpenApiKeyStatusEnum status = OpenApiKeyStatusEnum.resolve(owned.getStatus(), owned.getExpiresAt(), now);
        if (status == OpenApiKeyStatusEnum.REVOKED) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_ALREADY_REVOKED);
        }
        if (status == OpenApiKeyStatusEnum.EXPIRED) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_EXPIRED_CANNOT_UPDATE);
        }

        int updated = openApiKeyMapper.renameActiveKey(openApiKeyId, userId, trimmedName, now);
        if (updated < 1) {
            OpenApiKeyDO latest = openApiKeyMapper.selectOwnedKey(openApiKeyId, userId);
            if (latest == null) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND);
            }
            OpenApiKeyStatusEnum latestStatus = OpenApiKeyStatusEnum.resolve(
                    latest.getStatus(), latest.getExpiresAt(), LocalDateTime.now(clock));
            if (latestStatus == OpenApiKeyStatusEnum.REVOKED) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_ALREADY_REVOKED);
            }
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_EXPIRED_CANNOT_UPDATE);
        }

        log.info("[openapi-key] 密钥已重命名: userId={}, keyId={}, keyPrefix={}",
                userId, openApiKeyId, owned.getKeyPrefix());

        OpenApiKeyRenameRespDTO resp = new OpenApiKeyRenameRespDTO();
        resp.setOpenApiKeyId(String.valueOf(openApiKeyId));
        resp.setName(trimmedName);
        resp.setMaskedKey(keyGenerator.mask(owned.getKeyPrefix(), owned.getKeySuffix()));
        resp.setStatus(OpenApiKeyStatusEnum.ACTIVE.name());
        resp.setUpdatedAt(formatTime(now));
        return resp;
    }

    /**
     * 吊销当前用户的一把 OpenAPI 密钥（吊销后立即失效，不可恢复）。
     *
     * @param userId       当前用户业务 ID
     * @param openApiKeyId OpenAPI Key 业务 ID
     * @return 成功返回 {@code true}
     */
    @UserSecuritySerialized
    @Transactional(rollbackFor = Exception.class)
    public Boolean revokeKey(Long userId, Long openApiKeyId) {
        OpenApiKeyDO owned = openApiKeyMapper.selectOwnedKey(openApiKeyId, userId);
        if (owned == null) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_NOT_FOUND);
        }
        if (!Integer.valueOf(OpenApiKeyStatusEnum.STORED_ACTIVE).equals(owned.getStatus())) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_ALREADY_REVOKED);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        int updated = openApiKeyMapper.revokeOwnedKey(
                openApiKeyId, userId, now, OpenApiKeyRevokeReasonEnum.USER_REVOKED.name());
        if (updated < 1) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_ALREADY_REVOKED);
        }

        log.info("[openapi-key] 密钥已主动吊销: userId={}, keyId={}, keyPrefix={}",
                userId, openApiKeyId, owned.getKeyPrefix());
        return Boolean.TRUE;
    }

    /**
     * 账号注销异步清理入口：先经账号目录端口复核用户确已注销，再幂等批量吊销名下全部活跃密钥。
     *
     * @param userId 已注销用户业务 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void revokeClosedUserKeys(Long userId) {
        if (userId == null) {
            return;
        }
        var profile = userDirectory.findUser(userId);
        if (profile.isEmpty()
                || !Integer.valueOf(USER_STATUS_CLOSED).equals(profile.get().status())
                || !Integer.valueOf(USER_DEL_FLAG_CLOSED).equals(profile.get().delFlag())) {
            log.warn("[openapi-key] 忽略非注销用户的级联吊销调用: userId={}", userId);
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int revoked = openApiKeyMapper.revokeClosedUserKeys(
                userId, now, OpenApiKeyRevokeReasonEnum.USER_CLOSED.name());
        log.info("[openapi-key] 已注销用户级联吊销完成: userId={}, revokedCount={}", userId, revoked);
    }

    private String validateAndTrimName(String rawName) {
        if (rawName == null) {
            throw new ClientException("密钥名称不能为空", BaseErrorCode.CLIENT_ERROR);
        }
        String trimmed = rawName.trim();
        if (trimmed.isEmpty()) {
            throw new ClientException("密钥名称不能为空", BaseErrorCode.CLIENT_ERROR);
        }
        if (trimmed.length() > MAX_KEY_NAME_LENGTH) {
            throw new ClientException("密钥名称不能超过64个字符", BaseErrorCode.CLIENT_ERROR);
        }
        return trimmed;
    }

    private OpenApiKeyItemRespDTO toItemDto(OpenApiKeyDO row, LocalDateTime now) {
        OpenApiKeyStatusEnum status = OpenApiKeyStatusEnum.resolve(row.getStatus(), row.getExpiresAt(), now);
        OpenApiKeyItemRespDTO dto = new OpenApiKeyItemRespDTO();
        dto.setOpenApiKeyId(String.valueOf(row.getOpenApiKeyId()));
        dto.setName(row.getName());
        dto.setMaskedKey(keyGenerator.mask(row.getKeyPrefix(), row.getKeySuffix()));
        dto.setExpiryPolicy(row.getExpiryPolicy());
        dto.setStatus(status.name());
        dto.setExpiresAt(formatTime(row.getExpiresAt()));
        dto.setLastUsedAt(formatTime(row.getLastUsedAt()));
        dto.setLastUsedIp(row.getLastUsedIp());
        dto.setRevokedAt(formatTime(row.getRevokedAt()));
        dto.setCreatedAt(formatTime(row.getCreateTime()));
        return dto;
    }

    private String formatTime(LocalDateTime time) {
        if (time == null) {
            return null;
        }
        return time.atZone(SHANGHAI).format(ISO_OFFSET_FORMATTER);
    }
}
