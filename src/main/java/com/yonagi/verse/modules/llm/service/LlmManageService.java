package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.yonagi.verse.common.cache.QueryCached;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import com.yonagi.verse.common.constant.RedisKeyConstant;
import com.yonagi.verse.modules.tenant.api.TenantActivityDraft;
import com.yonagi.verse.modules.tenant.api.TenantActivityTargetType;
import com.yonagi.verse.modules.tenant.api.TenantActivityType;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.llm.api.LLMProviderEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SensitiveUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceRemoveReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceRemovePreRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceInfoRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceListRespDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.yonagi.verse.common.cache.QueryCacheTtl.*;
import static com.yonagi.verse.common.constant.RedisKeyConstant.*;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/22 11:07
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmManageService {

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteClosedUsersServices(Long userId) {
        llmServiceMapper.deleteClosedUsersServices(userId);
    }

    private static final String LLM_SERVICE_PREPARE_REMOVE_INFO = "此LLM将会被删除。删除后租户成员将无法再访问此模型，依赖此LLM的其他服务也会受到影响。" +
            "删除模型后将无法恢复。由于模型实例与模型服务ID唯一绑定，因此在删除模型后即使重新添加完全相同的模型也有可能会对存量业务带来影响。" +
            "建议在删除模型前观测模型的使用情况，并利用租户内公告进行周知租户成员，提前完成资源迁移。如有疑问，请联系技术支持。";

    private com.yonagi.verse.modules.llm.api.ModelBudgetConfigPort costConfiguration;
    @org.springframework.beans.factory.annotation.Autowired
    public void setCostConfiguration(com.yonagi.verse.modules.llm.api.ModelBudgetConfigPort service) { this.costConfiguration = service; }
    private final LlmServiceMapper llmServiceMapper;
    private final TenantAccessPort tenantAccess;
    private final AesUtil aesUtil;
    private final StringRedisTemplate stringRedisTemplate;
    private final UserDirectoryPort userDirectory;
    private final JwtUtil jwtUtil;
    private final RedissonClient redissonClient;
    private final LlmMetadataService metadataService;
    private final PricingConfigurationService pricingConfigurationService;
    private final TenantActivityPort activityRecorder;
    private final LlmServiceCapabilityMapper capabilityMapper;

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean addLlmService(Long userId, Long tenantId, LlmServiceAddReqDTO requestParam) {
        validateTenantAndMembership(userId, tenantId);
        if (costConfiguration != null) costConfiguration.requireAdmin(tenantId, userId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(com.yonagi.verse.modules.identity.api.UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }

        Long exists = llmServiceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getName, requestParam.getName())
                .eq(LlmServiceDO::getDelFlag, 0));
        if (exists != null && exists != 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
        }

        RLock lock = redissonClient.getLock(RedisKeyConstant.LLM_LOCK_KEY + tenantId + ":" + requestParam.getName());

        try {
            if (lock.tryLock(3, 30, TimeUnit.SECONDS)) {
                try {
                    List<CapabilityBindingReqDTO> bindings = CapabilityConfiguration.normalize(requestParam.getCapabilities());
                    var credentialMode = CapabilityConfiguration.validate(requestParam.getProvider(),
                            requestParam.getCredentialMode(), requestParam.getApiUrl(), requestParam.getApiKey(),
                            requestParam.getProviderSettings(), bindings);
                    String encryptApiKey = credentialMode.name().equals("API_KEY")
                            ? aesUtil.encrypt(requestParam.getApiKey()) : null;
                    Long llmServiceId = SnowflakeIdUtil.nextId();
                    LlmServiceDO llmServiceDO = LlmServiceDO.builder()
                            .serviceId(llmServiceId)
                            .tenantId(tenantId)
                            .name(requestParam.getName())
                            .provider(requestParam.getProvider())
                            .apiUrl(requestParam.getApiUrl())
                            .apiKey(encryptApiKey)
                            .credentialMode(credentialMode.name())
                            .providerSettings(requestParam.getProviderSettings() == null ? null
                                    : JSON.toJSONString(requestParam.getProviderSettings()))
                            .modelName(requestParam.getModelName())
                            .description(normalizeDescription(requestParam.getDescription()))
                            .status(1)
                            .createdBy(userId)
                            .rateLimitRpm(requestParam.getRpm())
                            .rateLimitTpm(requestParam.getTpm())
                            .contextWindow(requestParam.getContextWindow())
                            .maxOutputTokens(requestParam.getMaxOutputTokens())
                            .build();
                    validateTokenLimits(null, llmServiceDO.getContextWindow(), llmServiceDO.getMaxOutputTokens(), true);
                    int insert = llmServiceMapper.insert(llmServiceDO);
                    if (insert < 1) {
                        log.error("insert LLM service error: userId {}, tenantId {}", userId, tenantId);
                        throw new ServerException(LlmManageErrorCodeEnum.LLM_ADD_FAILED);
                    }
                    metadataService.replaceTags(llmServiceId, requestParam.getTagCodes());
                    if (requestParam.getPricing() != null) {
                        pricingConfigurationService.replace(userId, llmServiceDO, requestParam.getPricing());
                        llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                                .eq(LlmServiceDO::getServiceId, llmServiceId)
                                .set(LlmServiceDO::getActivePricingId, llmServiceDO.getActivePricingId()));
                    }
                    if (costConfiguration != null) costConfiguration.create(userId, tenantId, llmServiceId,
                            requestParam.getCostLimit(), requestParam.getCostWarning(), requestParam.getPricing());
                    // 新模型没有旧绑定，直接插入，避免空范围 DELETE 的间隙锁阻塞并发创建。
                    insertCapabilities(llmServiceId, bindings);
                    record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_CREATED).actor(userId)
                            .target(TenantActivityTargetType.LLM_SERVICE, llmServiceId, llmServiceDO.getName())
                            .detail("provider", llmServiceDO.getProvider()).detail("modelName", llmServiceDO.getModelName()));

                    // 查询缓存由 SQL 写拦截器统一失效，提交后按需重建。
                    return Boolean.TRUE;
                } finally {
                    lock.unlock();
                }
            } else {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("llm name lock interrupt for name {}", requestParam.getName(), e);
            throw new ServerException(LlmManageErrorCodeEnum.THREAD_INTERRUPTED);
        } catch (Exception e) {
            if (e instanceof AbstractException) {
                throw e;
            }
            log.error("add LLM service error: userId {}, tenantId {}", userId, tenantId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_ADD_FAILED);
        }
    }

    @QueryCached(name = "LlmManageServiceImpl.listLlmService", keyPrefix = LLM_SERVICE_MANAGE_LIST_KEY, seconds = HOURS_4, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_llm_service", "t_llm_service_capability", "t_llm_service_tag", "t_llm_tag", "t_llm_service_pricing", "t_llm_pricing_peak_period"})
    public LlmServiceListRespDTO listLlmService(Long userId, Long tenantId, Integer pageNum,
                                                Integer pageSize, String keyword, String tagCodes) {
        PaginationPolicy.validate(pageNum, pageSize, PaginationPolicy.MAX_PAGE_SIZE,
                LlmManageErrorCodeEnum.PAGINATION_PARAM_INVALID);
        validateTenantAndMembership(userId, tenantId);
        String search = StrUtil.isBlank(keyword) ? null : keyword.trim();
        List<String> filters = StrUtil.isBlank(tagCodes) ? List.of() : Arrays.stream(tagCodes.split(","))
                .map(String::trim).filter(StrUtil::isNotBlank).distinct().toList();
        metadataService.validateCodes(filters);
        // 别名映射只遍历固定枚举；模型数据筛选和分页始终由数据库执行。
        List<String> providers = search == null ? List.of() : Arrays.stream(LLMProviderEnum.values())
                .filter(provider -> StrUtil.containsIgnoreCase(provider.getDisplayName(), search)
                        || (provider.getAliases() != null && Arrays.stream(provider.getAliases())
                        .anyMatch(alias -> StrUtil.containsIgnoreCase(alias, search))))
                .map(LLMProviderEnum::getProvider).toList();
        Page<com.yonagi.verse.modules.llm.infra.projection.LlmServiceListProjection> requested = new Page<>(pageNum, pageSize);
        // 总数必须保留与列表相同的创建者和计费关联语义。
        requested.setOptimizeJoinOfCountSql(false);
        Page<com.yonagi.verse.modules.llm.infra.projection.LlmServiceListProjection> page = llmServiceMapper.selectPageByTenantId(
                requested, tenantId, search, providers, StrUtil.isBlank(tagCodes) ? null : filters);
        List<LlmServiceListRespDTO.LlmServiceInfo> records = page.getRecords().stream()
                .map(row -> new LlmServiceListRespDTO.LlmServiceInfo()
                        .setServiceId(row.getServiceId())
                        .setName(row.getName())
                        .setModelName(row.getModelName())
                        .setProvider(row.getProvider())
                        .setDescription(row.getDescription())
                        .setStatus(row.getStatus())
                        .setCreatedByUsername(row.getCreatedByUsername())
                        .setContextWindow(row.getContextWindow())
                        .setMaxOutputTokens(row.getMaxOutputTokens())
                        .setBillingStatus(row.getBillingStatus())
                        .setCurrency(row.getCurrency()))
                .toList();
        if (!records.isEmpty()) {
            List<Long> ids = records.stream().map(LlmServiceListRespDTO.LlmServiceInfo::getServiceId).toList();
            Map<Long, List<String>> tags = metadataService.tagsByServiceIds(ids);
            Map<Long, List<LlmServiceCapabilityDO>> capabilities = capabilityMapper.selectList(
                            Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                                    .in(LlmServiceCapabilityDO::getServiceId, ids)
                                    .orderByAsc(LlmServiceCapabilityDO::getId))
                    .stream().collect(Collectors.groupingBy(LlmServiceCapabilityDO::getServiceId));
            records.forEach(info -> {
                info.setTagCodes(tags.getOrDefault(info.getServiceId(), List.of()));
                info.setCapabilities(capabilityBindings(capabilities.getOrDefault(info.getServiceId(), List.of())));
            });
        }
        return new LlmServiceListRespDTO().setServiceInfoList(records)
                .setTotal(page.getTotal()).setTotalPages(page.getPages()).setPage(pageNum).setPageSize(pageSize);
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean updateLlmService(Long userId, Long tenantId, Long serviceId, LlmServiceUpdateReqDTO requestParam) {
        validateTenantAndMembership(userId, tenantId);

        // 部分更新：至少需要一个字段非空
        if (StrUtil.isBlank(requestParam.getName())
                && StrUtil.isBlank(requestParam.getApiUrl())
                && StrUtil.isBlank(requestParam.getApiKey())
                && StrUtil.isBlank(requestParam.getModelName())
                && requestParam.getDescription() == null
                && requestParam.getRpm() == null
                && requestParam.getTpm() == null
                && requestParam.getFallbackServiceId() == null
                && requestParam.getTagCodes() == null
                && requestParam.getContextWindow() == null
                && requestParam.getMaxOutputTokens() == null
                && requestParam.getPricing() == null
                && requestParam.getCostLimit() == null && requestParam.getCostWarning() == null) {
            if (requestParam.getCapabilities() == null && requestParam.getCredentialMode() == null
                    && requestParam.getProviderSettings() == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_UPDATE_PARAM_EMPTY);
            }
        }
        if (costConfiguration != null) {
            costConfiguration.requireAdmin(tenantId, userId);
            costConfiguration.lockService(tenantId, serviceId);
        }
        // 查询对应的服务是否存在 or 是否启用
        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        } else if (llmServiceDO.getStatus() == 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_CAN_NOT_UPDATE);
        }
        if (costConfiguration != null && (requestParam.getPricing() != null || requestParam.getCostLimit() != null || requestParam.getCostWarning() != null))
            costConfiguration.mergeForEdit(userId, tenantId, serviceId, requestParam.getCostLimit(), requestParam.getCostWarning(), requestParam.getPricing());
        List<CapabilityBindingReqDTO> bindings = requestParam.getCapabilities() == null
                ? getCapabilities(serviceId) : CapabilityConfiguration.normalize(requestParam.getCapabilities());
        Long fallbackId = requestParam.getFallbackServiceId() == null ? llmServiceDO.getFallbackServiceId()
                : requestParam.getFallbackServiceId() > 0 ? requestParam.getFallbackServiceId() : null;
        if (fallbackId != null) validateFallback(tenantId, serviceId, fallbackId, bindings);
        String mode = requestParam.getCredentialMode() == null ? llmServiceDO.getCredentialMode() : requestParam.getCredentialMode();
        Map<String, String> settings = requestParam.getProviderSettings() == null
                ? parseSettings(llmServiceDO.getProviderSettings()) : requestParam.getProviderSettings();
        if (requestParam.getCapabilities() != null || requestParam.getCredentialMode() != null
                || requestParam.getProviderSettings() != null || StrUtil.isNotBlank(requestParam.getApiUrl())
                || StrUtil.isNotBlank(requestParam.getApiKey())) {
            CapabilityConfiguration.validate(llmServiceDO.getProvider(), mode,
                    StrUtil.isNotBlank(requestParam.getApiUrl()) ? requestParam.getApiUrl() : llmServiceDO.getApiUrl(),
                    StrUtil.isNotBlank(requestParam.getApiKey()) ? requestParam.getApiKey() : llmServiceDO.getApiKey(),
                    settings, bindings);
        }
        validateTokenLimits(llmServiceDO, requestParam.getContextWindow(), requestParam.getMaxOutputTokens(), false);
        List<String> oldTagCodes = requestParam.getTagCodes() == null
                ? null
                : metadataService.tags(serviceId);
        List<String> changedFields = llmChangedFields(llmServiceDO, requestParam, oldTagCodes);

        String newName = StrUtil.isBlank(requestParam.getName()) ? null : requestParam.getName().trim();
        boolean nameChanged = newName != null && !newName.equals(llmServiceDO.getName());

        if (hasServiceFieldUpdate(requestParam)) {
            if (nameChanged) {
                checkNameUniqueAndUpdate(tenantId, serviceId, newName, requestParam);
            } else {
                doUpdateService(tenantId, serviceId, requestParam);
            }
        }
        if (requestParam.getTagCodes() != null) {
            metadataService.replaceTags(serviceId, requestParam.getTagCodes());
        }
        if (requestParam.getPricing() != null) {
            pricingConfigurationService.replace(userId, llmServiceDO, requestParam.getPricing());
            llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, serviceId)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .set(LlmServiceDO::getActivePricingId, llmServiceDO.getActivePricingId()));
        }

        if (requestParam.getCapabilities() != null) replaceCapabilities(serviceId, bindings);
        if (!changedFields.isEmpty()) record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_UPDATED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, serviceId, newName == null ? llmServiceDO.getName() : newName)
                .detail("changedFields", changedFields)
                .detail("credentialChanged", StrUtil.isNotBlank(requestParam.getApiKey())));
        return Boolean.TRUE;
    }

    /**
     * 判断本次请求是否包含模型服务表字段更新，避免标签或计费单独更新时生成空 SET SQL。
     */
    private boolean hasServiceFieldUpdate(LlmServiceUpdateReqDTO requestParam) {
        return StrUtil.isNotBlank(requestParam.getName())
                || StrUtil.isNotBlank(requestParam.getApiUrl())
                || StrUtil.isNotBlank(requestParam.getApiKey())
                || StrUtil.isNotBlank(requestParam.getModelName())
                || requestParam.getDescription() != null
                || requestParam.getRpm() != null
                || requestParam.getTpm() != null
                || requestParam.getFallbackServiceId() != null
                || requestParam.getContextWindow() != null
                || requestParam.getMaxOutputTokens() != null
                || requestParam.getCredentialMode() != null
                || requestParam.getProviderSettings() != null;
    }

    /**
     * 名称变更时的更新：加分布式锁并在锁内重查，保证并发下的名称唯一性。
     */
    private void checkNameUniqueAndUpdate(Long tenantId, Long serviceId, String newName,
                                          LlmServiceUpdateReqDTO requestParam) {
        RLock lock = redissonClient.getLock(RedisKeyConstant.LLM_LOCK_KEY + tenantId + ":" + newName);
        try {
            if (!lock.tryLock(3, 30, TimeUnit.SECONDS)) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            try {
                Long dup = llmServiceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                        .eq(LlmServiceDO::getTenantId, tenantId)
                        .eq(LlmServiceDO::getName, newName)
                        .ne(LlmServiceDO::getServiceId, serviceId)
                        .eq(LlmServiceDO::getDelFlag, 0));
                if (dup != null && dup > 0) {
                    throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
                }
                doUpdateService(tenantId, serviceId, requestParam);
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("llm name lock interrupt for name {}", newName, e);
            throw new ServerException(LlmManageErrorCodeEnum.THREAD_INTERRUPTED);
        } catch (AbstractException e) {
            throw e;
        } catch (Exception e) {
            log.error("update LLM error: tenantId {} serviceId {}", tenantId, serviceId, e);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_UPDATE_FAILED);
        }
    }

    /**
     * 仅更新请求中非空的字段。
     */
    private void doUpdateService(Long tenantId, Long serviceId, LlmServiceUpdateReqDTO requestParam) {
        LambdaUpdateWrapper<LlmServiceDO> updateWrapper = Wrappers.lambdaUpdate(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId);
        if (StrUtil.isNotBlank(requestParam.getName())) {
            updateWrapper.set(LlmServiceDO::getName, requestParam.getName().trim());
        }
        if (StrUtil.isNotBlank(requestParam.getApiUrl())) {
            updateWrapper.set(LlmServiceDO::getApiUrl, requestParam.getApiUrl());
        }
        if (StrUtil.isNotBlank(requestParam.getModelName())) {
            updateWrapper.set(LlmServiceDO::getModelName, requestParam.getModelName());
        }
        if (StrUtil.isNotBlank(requestParam.getApiKey())) {
            updateWrapper.set(LlmServiceDO::getApiKey, aesUtil.encrypt(requestParam.getApiKey()));
        }
        if (requestParam.getCredentialMode() != null) {
            updateWrapper.set(LlmServiceDO::getCredentialMode, requestParam.getCredentialMode());
            if (!"API_KEY".equals(requestParam.getCredentialMode())) updateWrapper.set(LlmServiceDO::getApiKey, null);
        }
        if (requestParam.getProviderSettings() != null) {
            updateWrapper.set(LlmServiceDO::getProviderSettings, JSON.toJSONString(requestParam.getProviderSettings()));
        }
        if (requestParam.getDescription() != null) {
            updateWrapper.set(LlmServiceDO::getDescription, normalizeDescription(requestParam.getDescription()));
        }
        if (requestParam.getRpm() != null) {
            updateWrapper.set(LlmServiceDO::getRateLimitRpm, requestParam.getRpm() > 0 ? requestParam.getRpm() : null);
        }
        if (requestParam.getTpm() != null) {
            updateWrapper.set(LlmServiceDO::getRateLimitTpm, requestParam.getTpm() > 0 ? requestParam.getTpm() : null);
        }
        if (requestParam.getFallbackServiceId() != null) {
            Long fallbackServiceId = requestParam.getFallbackServiceId() > 0
                    ? requestParam.getFallbackServiceId()
                    : null;
            if (fallbackServiceId != null) {
                List<CapabilityBindingReqDTO> effectiveBindings = requestParam.getCapabilities() == null
                        ? getCapabilities(serviceId)
                        : CapabilityConfiguration.normalize(requestParam.getCapabilities());
                validateFallback(tenantId, serviceId, fallbackServiceId, effectiveBindings);
            }
            updateWrapper.set(LlmServiceDO::getFallbackServiceId, fallbackServiceId);
        }
        if (requestParam.getContextWindow() != null) {
            updateWrapper.set(LlmServiceDO::getContextWindow,
                    requestParam.getContextWindow() == 0 ? null : requestParam.getContextWindow());
        }
        if (requestParam.getMaxOutputTokens() != null) {
            updateWrapper.set(LlmServiceDO::getMaxOutputTokens,
                    requestParam.getMaxOutputTokens() == 0 ? null : requestParam.getMaxOutputTokens());
        }
        int update = llmServiceMapper.update(updateWrapper);
        if (update < 1) {
            log.error("update LLM service error: tenantId {}, serviceId {}", tenantId, serviceId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_UPDATE_FAILED);
        }
    }

    /**
     * 模型介绍统一去除首尾空白，空白内容按未配置处理。
     */
    private String normalizeDescription(String description) {
        return StrUtil.isBlank(description) ? null : description.trim();
    }

    @QueryCached(name = "LlmManageServiceImpl.getLlmInfo", keyPrefix = LLM_SERVICE_MANAGE_INFO_KEY, seconds = HOURS_4, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_llm_service", "t_llm_service_capability", "t_llm_service_tag", "t_llm_tag", "t_llm_service_pricing", "t_llm_pricing_peak_period"})
    public LlmServiceInfoRespDTO getLlmInfo(Long userId, Long tenantId, Long serviceId) {
        validateTenantAndMembership(userId, tenantId);
        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);

        Long createdByUserId = llmServiceDO.getCreatedBy();
        String createUsername = userDirectory.findActiveUser(createdByUserId)
                .map(UserDirectoryPort.UserProfileView::username)
                .orElse("已注销用户");
        String maskedApiKey = llmServiceDO.getApiKey() == null ? null
                : SensitiveUtil.maskApiKey(aesUtil.decrypt(llmServiceDO.getApiKey()));

        LlmServiceInfoRespDTO respDTO = new LlmServiceInfoRespDTO();
        // 供应商配置在实体中是 JSON 字符串，跳过自动复制，随后显式解析为 Map。
        BeanUtil.copyProperties(llmServiceDO, respDTO, "providerSettings");
        respDTO.setCreatedByUsername(createUsername);
        respDTO.setApiKey(maskedApiKey);
        respDTO.setProviderSettings(parseSettings(llmServiceDO.getProviderSettings()));
        respDTO.setCapabilities(getCapabilities(serviceId));
        respDTO.setTagCodes(metadataService.tags(serviceId));
        respDTO.setPricing(pricingConfigurationService.current(serviceId));
        return respDTO;
    }

    private void validateTokenLimits(LlmServiceDO existing, Long contextWindow,
                                     Long maxOutputTokens, boolean create) {
        if (create && (notPositive(contextWindow) || notPositive(maxOutputTokens))) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_TOKEN_LIMIT_INVALID);
        }
        if (!create && (negative(contextWindow) || negative(maxOutputTokens))) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_TOKEN_LIMIT_INVALID);
        }
        Long finalContext = resolveTokenLimit(
                contextWindow, existing == null ? null : existing.getContextWindow()
        );
        Long finalOutput = resolveTokenLimit(
                maxOutputTokens, existing == null ? null : existing.getMaxOutputTokens()
        );
        if ((finalContext != null && finalContext <= 0) || (finalOutput != null && finalOutput <= 0)
                || (finalContext != null && finalOutput != null && finalOutput > finalContext)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_TOKEN_LIMIT_INVALID);
        }
    }

    private boolean notPositive(Long value) {
        return value != null && value <= 0;
    }

    private boolean negative(Long value) {
        return value != null && value < 0;
    }

    private Long resolveTokenLimit(Long requested, Long existing) {
        if (requested == null) {
            return existing;
        }
        return requested == 0 ? null : requested;
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean disableLlmService(Long userId, Long tenantId, Long serviceId) {
        validateTenantAndMembership(userId, tenantId);
        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        } else if (llmServiceDO.getStatus() == 0) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED);
        }
        int update = llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0)
                .set(LlmServiceDO::getStatus, 0));
        if (update < 1) {
            log.error("disable llm failed: serviceId {}", serviceId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_DISABLE_FAILED);
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_DISABLED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, serviceId, llmServiceDO.getName()));
        // 删缓存
        stringRedisTemplate.delete(RedisKeyConstant.LLM_SERVICE_INFO_KEY + serviceId);
        stringRedisTemplate.delete(RedisKeyConstant.LLM_SERVICE_LIST_KEY + tenantId);
        stringRedisTemplate.opsForHash().delete(
                RedisKeyConstant.LLM_SERVICE_ROUTE_KEY + tenantId, llmServiceDO.getName()
        );
        return Boolean.TRUE;
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean enableLlmService(Long userId, Long tenantId, Long serviceId) {
        validateTenantAndMembership(userId, tenantId);
        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        } else if (llmServiceDO.getStatus() == 1) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_HAS_BEEN_ENABLED);
        }
        int update = llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0)
                .set(LlmServiceDO::getStatus, 1));
        if (update < 1) {
            log.error("enable llm failed: serviceId {}", serviceId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_ENABLE_FAILED);
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_ENABLED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, serviceId, llmServiceDO.getName()));
        llmServiceDO.setStatus(1);
        return Boolean.TRUE;
    }

    public LlmServiceRemovePreRespDTO prepareRemoveLlmService(Long userId, Long tenantId, Long serviceId) {
        validateTenantAndMembership(userId, tenantId);
        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }
        String removeLlmToken = jwtUtil.generateRemoveLlmToken(serviceId, tenantId, 5 * 60 * 1000L);
        Date expiresAt = new Date(System.currentTimeMillis() + 5 * 60 * 1000L);
        stringRedisTemplate.opsForValue().set(
                RedisKeyConstant.LLM_REMOVE_TOKEN_KEY + serviceId,
                removeLlmToken,
                5,
                TimeUnit.MINUTES
        );

        return new LlmServiceRemovePreRespDTO(LLM_SERVICE_PREPARE_REMOVE_INFO, removeLlmToken, expiresAt);
    }

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Boolean removeLlmService(Long userId, Long tenantId, Long serviceId, LlmServiceRemoveReqDTO requestParam) {
        validateTenantAndMembership(userId, tenantId);
        String requestToken = requestParam.getToken();
        String cachedToken = stringRedisTemplate.opsForValue().get(RedisKeyConstant.LLM_REMOVE_TOKEN_KEY + serviceId);
        if (cachedToken == null || !cachedToken.equals(requestToken)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_REMOVE_TOKEN_EXPIRED);
        }
        boolean validateResult = jwtUtil.validateToken(requestToken);
        if (!validateResult) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_REMOVE_TOKEN_EXPIRED);
        }

        LlmServiceDO llmServiceDO = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }
        int update = llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0)
                .set(LlmServiceDO::getDelFlag, 1));
        if (update < 1) {
            // 寻找是否已经有过删除记录，如果有那就复用
            LlmServiceDO deletedRecord = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, serviceId)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .eq(LlmServiceDO::getDelFlag, 1));
            if (deletedRecord == null) {
                log.error("remove llm failed: serviceId {}", serviceId);
                throw new ServerException(LlmManageErrorCodeEnum.LLM_REMOVE_FAILED);
            }
            llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, serviceId)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .eq(LlmServiceDO::getDelFlag, 1)
                    .set(LlmServiceDO::getUpdateTime, new Date()));
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_REMOVED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, serviceId, llmServiceDO.getName()));
        // 删除缓存
        stringRedisTemplate.delete(RedisKeyConstant.LLM_SERVICE_INFO_KEY + serviceId);
        stringRedisTemplate.delete(RedisKeyConstant.LLM_REMOVE_TOKEN_KEY + serviceId);
        stringRedisTemplate.delete(RedisKeyConstant.LLM_SERVICE_LIST_KEY + tenantId);
        stringRedisTemplate.opsForHash().delete(
                RedisKeyConstant.LLM_SERVICE_ROUTE_KEY + tenantId, llmServiceDO.getName()
        );
        return Boolean.TRUE;
    }

    @QueryCached(name = "LlmManageServiceImpl.getLlmServiceCount", keyPrefix = LLM_SERVICE_COUNT_KEY, seconds = HOURS_4, access = TenantQueryAccess.class,
            tables = {"t_tenant", "t_user_tenant", "t_user", "t_llm_service", "t_llm_service_capability", "t_llm_service_tag", "t_llm_tag", "t_llm_service_pricing", "t_llm_pricing_peak_period"})
    public Integer getLlmServiceCount(Long userId, Long tenantId) {
        validateTenantAndMembership(userId, tenantId);
        return Math.toIntExact(llmServiceMapper.countByTenantId(tenantId));
    }

    @QueryCached(name = "LlmManageServiceImpl.listTags", keyPrefix = LLM_SERVICE_TAG_LIST_KEY, seconds = HOURS_12, access = NoQueryAccess.class,
            tables = {"t_llm_tag"})
    public List<com.yonagi.verse.modules.llm.web.dto.TagInfoRespDTO> listTags() {
        return metadataService.catalogue();
    }

    /**
     * 校验备用模型：不能映射到自身，且必须是同租户内启用且未删除的服务。
     */
    private void validateFallback(Long tenantId, Long serviceId, Long fallbackServiceId) {
        validateFallback(tenantId, serviceId, fallbackServiceId, getCapabilities(serviceId));
    }

    private void validateFallback(Long tenantId, Long serviceId, Long fallbackServiceId,
                                  List<CapabilityBindingReqDTO> sourceBindings) {
        if (serviceId.equals(fallbackServiceId)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_FALLBACK_ID_INVALID);
        }
        LlmServiceDO fallback = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, fallbackServiceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getStatus, 1)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (fallback == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID);
        }
        List<CapabilityBindingReqDTO> targetBindings = getCapabilities(fallbackServiceId);
        for (CapabilityBindingReqDTO source : sourceBindings) {
            if (Boolean.FALSE.equals(source.getEnabled())) continue;
            boolean compatible = targetBindings.stream().anyMatch(target ->
                    source.getOperation().equals(target.getOperation()) && !Boolean.FALSE.equals(target.getEnabled()));
            if (!compatible) throw new ClientException(LlmManageErrorCodeEnum.LLM_FALLBACK_INVALID);
        }
    }

    private void validateTenantAndMembership(Long userId, Long tenantId) {
        tenantAccess.requireMember(userId, tenantId);
    }

    /** 原子替换能力绑定；服务更新事务同时清除路由缓存。 */
    private void replaceCapabilities(Long serviceId, List<CapabilityBindingReqDTO> bindings) {
        capabilityMapper.delete(Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                .eq(LlmServiceCapabilityDO::getServiceId, serviceId));
        insertCapabilities(serviceId, bindings);
    }

    private void insertCapabilities(Long serviceId, List<CapabilityBindingReqDTO> bindings) {
        for (CapabilityBindingReqDTO binding : bindings) {
            LlmServiceCapabilityDO row = new LlmServiceCapabilityDO();
            row.setServiceId(serviceId);
            row.setOperation(binding.getOperation());
            row.setUpstreamProtocol(binding.getUpstreamProtocol());
            row.setEnabled(Boolean.FALSE.equals(binding.getEnabled()) ? 0 : 1);
            capabilityMapper.insert(row);
        }
    }

    private List<CapabilityBindingReqDTO> getCapabilities(Long serviceId) {
        List<LlmServiceCapabilityDO> rows = capabilityMapper.selectList(Wrappers.lambdaQuery(LlmServiceCapabilityDO.class)
                .eq(LlmServiceCapabilityDO::getServiceId, serviceId));
        return capabilityBindings(rows);
    }

    private List<CapabilityBindingReqDTO> capabilityBindings(List<LlmServiceCapabilityDO> rows) {
        if (rows.isEmpty()) return CapabilityConfiguration.normalize(null);
        return rows.stream().map(row -> {
            CapabilityBindingReqDTO binding = new CapabilityBindingReqDTO();
            binding.setOperation(row.getOperation());
            binding.setUpstreamProtocol(row.getUpstreamProtocol());
            binding.setEnabled(Integer.valueOf(1).equals(row.getEnabled()));
            return binding;
        }).toList();
    }

    private Map<String, String> parseSettings(String json) {
        if (StrUtil.isBlank(json)) return Map.of();
        return JSON.parseObject(json, new com.alibaba.fastjson2.TypeReference<Map<String, String>>() {});
    }

    private List<String> llmChangedFields(LlmServiceDO old, LlmServiceUpdateReqDTO request,
                                          List<String> oldTagCodes) {
        java.util.ArrayList<String> fields = new java.util.ArrayList<>();
        if (StrUtil.isNotBlank(request.getName()) && !Objects.equals(old.getName(), request.getName().trim())) fields.add("name");
        if (StrUtil.isNotBlank(request.getApiUrl()) && !Objects.equals(old.getApiUrl(), request.getApiUrl())) fields.add("apiUrl");
        if (StrUtil.isNotBlank(request.getModelName()) && !Objects.equals(old.getModelName(), request.getModelName())) fields.add("modelName");
        if (request.getDescription() != null && !Objects.equals(old.getDescription(), normalizeDescription(request.getDescription()))) fields.add("description");
        if (request.getRpm() != null
                && !Objects.equals(old.getRateLimitRpm(), request.getRpm() > 0 ? request.getRpm() : null)) fields.add("rateLimitRpm");
        if (request.getTpm() != null
                && !Objects.equals(old.getRateLimitTpm(), request.getTpm() > 0 ? request.getTpm() : null)) fields.add("rateLimitTpm");
        if (request.getFallbackServiceId() != null
                && !Objects.equals(old.getFallbackServiceId(), request.getFallbackServiceId() > 0 ? request.getFallbackServiceId() : null)) fields.add("fallbackServiceId");
        if (request.getTagCodes() != null
                && !new java.util.LinkedHashSet<>(oldTagCodes == null ? List.of() : oldTagCodes)
                .equals(new java.util.LinkedHashSet<>(request.getTagCodes()))) fields.add("tags");
        if (request.getContextWindow() != null
                && !Objects.equals(old.getContextWindow(), request.getContextWindow() == 0 ? null : request.getContextWindow())) fields.add("contextWindow");
        if (request.getMaxOutputTokens() != null
                && !Objects.equals(old.getMaxOutputTokens(), request.getMaxOutputTokens() == 0 ? null : request.getMaxOutputTokens())) fields.add("maxOutputTokens");
        if (request.getPricing() != null) fields.add("pricing");
        if (StrUtil.isNotBlank(request.getApiKey())) fields.add("credential");
        if (request.getCredentialMode() != null) fields.add("credentialMode");
        if (request.getProviderSettings() != null) fields.add("providerSettings");
        if (request.getCapabilities() != null) fields.add("capabilities");
        return fields;
    }

    private void record(Long tenantId, TenantActivityDraft draft) {
        activityRecorder.record(tenantId, draft);
    }
}
