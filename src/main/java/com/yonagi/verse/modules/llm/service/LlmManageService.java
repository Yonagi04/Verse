package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.cache.NoQueryAccess;
import com.yonagi.verse.common.validation.PaginationPolicy;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yonagi.verse.modules.identity.api.UserDirectoryPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort.TenantSnapshot;
import com.yonagi.verse.modules.tenant.api.TenantActivityPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantQueryAccess;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.PricingConfigReqDTO;
import com.yonagi.verse.modules.llm.api.PricingConfigRespDTO;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.llm.domain.LlmPlanPolicy;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;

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
import com.yonagi.verse.common.convention.errorcode.BaseErrorCode;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.common.enums.RoleEnum;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.LLMProviderEnum;
import com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelBudgetConfigPort;
import com.yonagi.verse.common.security.JwtUtil;
import com.yonagi.verse.common.util.AesUtil;
import com.yonagi.verse.common.util.SensitiveUtil;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceCapabilityDO;
import com.yonagi.verse.modules.llm.infra.entity.LlmServiceRouteProfileDO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceCapabilityMapper;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceRouteProfileMapper;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import com.yonagi.verse.modules.llm.infra.mapper.LlmServiceMapper;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceAddReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceRemoveReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceUpdateReqDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceRemovePreRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceInfoRespDTO;
import com.yonagi.verse.modules.llm.web.dto.LlmServiceListRespDTO;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Date;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.yonagi.verse.common.cache.QueryCacheTtl.HOURS_4;
import static com.yonagi.verse.common.cache.QueryCacheTtl.HOURS_12;
import static com.yonagi.verse.common.constant.RedisKeyConstant.LLM_SERVICE_COUNT_KEY;
import static com.yonagi.verse.common.constant.RedisKeyConstant.LLM_SERVICE_MANAGE_INFO_KEY;
import static com.yonagi.verse.common.constant.RedisKeyConstant.LLM_SERVICE_MANAGE_LIST_KEY;
import static com.yonagi.verse.common.constant.RedisKeyConstant.LLM_SERVICE_TAG_LIST_KEY;

/**
 * @author Yonagi
 * @version 1.0
 * @program Verse
 * @description
 * @date 2026/08/22 11:07
 */
@Slf4j
@Service
public class LlmManageService {

    private static final long NAME_LOCK_WAIT_SECONDS = 3L;
    private static final long NAME_LOCK_LEASE_SECONDS = 30L;
    private static final String UK_TENANT_NAME_DEL = "uk_tenant_name_del";
    private static final String UK_SERVICE_ID = "uk_service_id";

    @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteClosedUsersServices(Long userId) {
        llmServiceMapper.deleteClosedUsersServices(userId);
    }

    private static final String LLM_SERVICE_PREPARE_REMOVE_INFO = "此LLM将会被删除。删除后租户成员将无法再访问此模型，依赖此LLM的其他服务也会受到影响。" +
            "删除模型后将无法恢复。由于模型实例与模型服务ID唯一绑定，因此在删除模型后即使重新添加完全相同的模型也有可能会对存量业务带来影响。" +
            "建议在删除模型前观测模型的使用情况，并利用租户内公告进行周知租户成员，提前完成资源迁移。如有疑问，请联系技术支持。";

    private ModelBudgetConfigPort costConfiguration;
    private LlmServiceRouteProfileMapper routeProfileMapper;

    @Autowired
    public void setCostConfiguration(ModelBudgetConfigPort service) {
        this.costConfiguration = service;
    }

    @Autowired(required = false)
    public void setRouteProfileMapper(LlmServiceRouteProfileMapper routeProfileMapper) {
        this.routeProfileMapper = routeProfileMapper;
    }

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
    private final TransactionTemplate readCommittedTx;

    /**
     * 唯一公共构造函数；以编程式 {@link TransactionTemplate} 严控分布式锁位于数据库事务之外。
     */
    public LlmManageService(LlmServiceMapper llmServiceMapper,
                            TenantAccessPort tenantAccess,
                            AesUtil aesUtil,
                            StringRedisTemplate stringRedisTemplate,
                            UserDirectoryPort userDirectory,
                            JwtUtil jwtUtil,
                            RedissonClient redissonClient,
                            LlmMetadataService metadataService,
                            PricingConfigurationService pricingConfigurationService,
                            TenantActivityPort activityRecorder,
                            LlmServiceCapabilityMapper capabilityMapper,
                            PlatformTransactionManager transactionManager) {
        this.llmServiceMapper = llmServiceMapper;
        this.tenantAccess = tenantAccess;
        this.aesUtil = aesUtil;
        this.stringRedisTemplate = stringRedisTemplate;
        this.userDirectory = userDirectory;
        this.jwtUtil = jwtUtil;
        this.redissonClient = redissonClient;
        this.metadataService = metadataService;
        this.pricingConfigurationService = pricingConfigurationService;
        this.activityRecorder = activityRecorder;
        this.capabilityMapper = capabilityMapper;
        this.readCommittedTx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readCommittedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    public Boolean addLlmService(Long userId, Long tenantId, LlmServiceAddReqDTO requestParam) {
        executeAddLlmService(userId, tenantId, requestParam, false);
        return Boolean.TRUE;
    }

    /**
     * 供开放平台创建模型服务，并在同一次 {@code READ_COMMITTED} 写事务提交前直接返回脱敏详情快照，
     * 消除提交后二次回查的并发删除竞态与缓存栅栏等待。
     */
    public LlmServiceInfoRespDTO addLlmServiceForOpenApi(Long userId, Long tenantId, LlmServiceAddReqDTO requestParam) {
        return executeAddLlmService(userId, tenantId, requestParam, true);
    }

    private LlmServiceInfoRespDTO executeAddLlmService(Long userId,
                                                       Long tenantId,
                                                       LlmServiceAddReqDTO requestParam,
                                                       boolean returnDetail) {
        // 锁前先做非锁权限校验与纯内存参数校验，防止越权请求制造锁竞争或错误差分。
        validateTenantAndMembership(userId, tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        String normalizedName = requestParam.getName() == null ? "" : requestParam.getName().trim();
        if (normalizedName.isEmpty()) {
            throw new ClientException("模型注册名称不能为空", BaseErrorCode.CLIENT_ERROR);
        }
        if (RouteAliasResolver.isReservedAlias(normalizedName)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_RESERVED);
        }
        List<CapabilityBindingReqDTO> bindings = CapabilityConfiguration.normalize(requestParam.getCapabilities());
        var credentialMode = CapabilityConfiguration.validate(requestParam.getProvider(),
                requestParam.getCredentialMode(), requestParam.getApiUrl(), requestParam.getApiKey(),
                requestParam.getProviderSettings(), bindings);
        validateTokenLimits(null, requestParam.getContextWindow(), requestParam.getMaxOutputTokens(), true);

        warnIfOuterTransactionActive("addLlmService");
        String lockKey = llmNameLockKey(tenantId, normalizedName);
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            locked = lock.tryLock(NAME_LOCK_WAIT_SECONDS, NAME_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            return readCommittedTx.execute(status -> addLlmServiceInTransaction(
                    userId, tenantId, normalizedName, requestParam, bindings, credentialMode.name(), returnDetail));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("llm name lock interrupt for tenantId={}, name={}",
                    tenantId, sanitizeForLog(normalizedName), e);
            throw new ServerException(LlmManageErrorCodeEnum.THREAD_INTERRUPTED);
        } catch (AbstractException e) {
            throw e;
        } catch (Exception e) {
            log.error("add LLM service error: userId={}, tenantId={}", userId, tenantId, e);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_ADD_FAILED);
        } finally {
            if (locked) {
                unlockSafely(lock, lockKey);
            }
        }
    }

    private LlmServiceInfoRespDTO addLlmServiceInTransaction(Long userId,
                                                           Long tenantId,
                                                           String normalizedName,
                                                           LlmServiceAddReqDTO requestParam,
                                                           List<CapabilityBindingReqDTO> bindings,
                                                           String credentialModeName,
                                                           boolean returnDetail) {
        // 全局锁序：首位加租户排他锁，早于 costConfiguration.requireAdmin（内部加 FOR SHARE），杜绝 S->X 锁升级死锁。
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForUpdate(tenantId);
        if (costConfiguration != null) {
            tenantAccess.requireMembership(userId, tenantId);
            costConfiguration.requireAdmin(tenantId, userId);
        } else {
            requireAdminMembership(userId, tenantId);
        }
        UserDirectoryPort.UserProfileView actor = userDirectory.lockActiveUserForShare(userId)
                .orElseThrow(() -> new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED));
        TenantPlanEntitlement entitlement = tenant.entitlement();
        long currentServices = llmServiceMapper.selectCount(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (currentServices >= entitlement.maxLlmServices()) {
            throw new ClientException(TenantPlanErrorCodeEnum.PLAN_LLM_SERVICE_LIMIT_EXCEEDED);
        }
        validateAddPlanEntitlements(entitlement, requestParam, bindings);
        if (hasActiveNameConflict(tenantId, normalizedName, null)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
        }

        String encryptApiKey = "API_KEY".equals(credentialModeName)
                ? aesUtil.encrypt(requestParam.getApiKey()) : null;
        Long llmServiceId = SnowflakeIdUtil.nextId();
        Date now = new Date();
        LlmServiceDO llmServiceDO = LlmServiceDO.builder()
                .serviceId(llmServiceId)
                .tenantId(tenantId)
                .name(normalizedName)
                .provider(requestParam.getProvider())
                .apiUrl(requestParam.getApiUrl())
                .apiKey(encryptApiKey)
                .credentialMode(credentialModeName)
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
        llmServiceDO.setCreateTime(now);
        int insert;
        try {
            insert = llmServiceMapper.insert(llmServiceDO);
        } catch (DuplicateKeyException e) {
            if (isNameDuplicateException(e, tenantId, normalizedName, null)) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            throw e;
        }
        if (insert < 1) {
            log.error("insert LLM service error: userId={}, tenantId={}", userId, tenantId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_ADD_FAILED);
        }
        metadataService.replaceTags(llmServiceId, requestParam.getTagCodes());
        if (requestParam.getPricing() != null) {
            pricingConfigurationService.replace(userId, llmServiceDO, requestParam.getPricing());
            llmServiceMapper.update(Wrappers.lambdaUpdate(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, llmServiceId)
                    .set(LlmServiceDO::getActivePricingId, llmServiceDO.getActivePricingId()));
        }
        if (costConfiguration != null) {
            costConfiguration.create(userId, tenantId, llmServiceId,
                    requestParam.getCostLimit(), requestParam.getCostWarning(), requestParam.getPricing());
        }
        // 新模型没有旧绑定，直接插入，避免空范围 DELETE 的间隙锁阻塞并发创建。
        insertCapabilities(llmServiceId, bindings);
        record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_CREATED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, llmServiceId, llmServiceDO.getName())
                .detail("provider", llmServiceDO.getProvider()).detail("modelName", llmServiceDO.getModelName()));

        // 查询缓存由 SQL 写拦截器统一失效，提交后按需重建。
        if (!returnDetail) {
            return null;
        }
        String maskedApiKey = "API_KEY".equals(credentialModeName) && requestParam.getApiKey() != null
                ? SensitiveUtil.maskApiKey(requestParam.getApiKey())
                : null;
        PricingConfigRespDTO pricingSnapshot = (requestParam.getPricing() == null
                || !Boolean.TRUE.equals(requestParam.getPricing().getEnabled()))
                ? disabledPricingSnapshot()
                : pricingConfigurationService.current(llmServiceId);
        return buildServiceInfoResp(
                llmServiceDO,
                actor.username() == null ? "已注销用户" : actor.username(),
                maskedApiKey,
                copyNormalizedCapabilities(bindings),
                requestParam.getTagCodes() == null ? List.of() : metadataService.tags(llmServiceId),
                pricingSnapshot);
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

    public Boolean updateLlmService(Long userId, Long tenantId, Long serviceId, LlmServiceUpdateReqDTO requestParam) {
        executeUpdateLlmService(userId, tenantId, serviceId, requestParam, false);
        return Boolean.TRUE;
    }

    /**
     * 供开放平台局部更新模型服务，并在同一次 {@code READ_COMMITTED} 写事务提交前直接返回更新后的脱敏详情快照。
     */
    public LlmServiceInfoRespDTO updateLlmServiceForOpenApi(Long userId,
                                                            Long tenantId,
                                                            Long serviceId,
                                                            LlmServiceUpdateReqDTO requestParam) {
        return executeUpdateLlmService(userId, tenantId, serviceId, requestParam, true);
    }

    private LlmServiceInfoRespDTO executeUpdateLlmService(Long userId,
                                                          Long tenantId,
                                                          Long serviceId,
                                                          LlmServiceUpdateReqDTO requestParam,
                                                          boolean returnDetail) {
        validateTenantAndMembership(userId, tenantId);
        tenantAccess.requireAdmin(userId, tenantId);
        if (isEmptyUpdate(requestParam)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_UPDATE_PARAM_EMPTY);
        }

        String requestedName = StrUtil.isBlank(requestParam.getName()) ? null : requestParam.getName().trim();
        if (requestedName != null && RouteAliasResolver.isReservedAlias(requestedName)) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_RESERVED);
        }
        if (requestedName == null) {
            return readCommittedTx.execute(status -> updateLlmServiceInTransaction(
                    userId, tenantId, serviceId, requestParam, null, returnDetail));
        }

        warnIfOuterTransactionActive("updateLlmService");
        String lockKey = llmNameLockKey(tenantId, requestedName);
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            locked = lock.tryLock(NAME_LOCK_WAIT_SECONDS, NAME_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            return readCommittedTx.execute(status -> updateLlmServiceInTransaction(
                    userId, tenantId, serviceId, requestParam, requestedName, returnDetail));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("llm name lock interrupt for tenantId={}, name={}",
                    tenantId, sanitizeForLog(requestedName), e);
            throw new ServerException(LlmManageErrorCodeEnum.THREAD_INTERRUPTED);
        } catch (AbstractException e) {
            throw e;
        } catch (Exception e) {
            log.error("update LLM error: tenantId={}, serviceId={}", tenantId, serviceId, e);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_UPDATE_FAILED);
        } finally {
            if (locked) {
                unlockSafely(lock, lockKey);
            }
        }
    }

    private LlmServiceInfoRespDTO updateLlmServiceInTransaction(Long userId,
                                                                Long tenantId,
                                                                Long serviceId,
                                                                LlmServiceUpdateReqDTO requestParam,
                                                                String requestedName,
                                                                boolean returnDetail) {
        TenantSnapshot tenant = tenantAccess.lockActiveTenantForShare(tenantId);
        if (costConfiguration != null) {
            tenantAccess.requireMembership(userId, tenantId);
            costConfiguration.requireAdmin(tenantId, userId);
            costConfiguration.lockService(tenantId, serviceId);
        } else {
            requireAdminMembership(userId, tenantId);
            if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
                throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
            }
            llmServiceMapper.lockByServiceId(tenantId, serviceId);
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
        List<CapabilityBindingReqDTO> oldBindings = getCapabilities(serviceId);
        List<CapabilityBindingReqDTO> bindings = requestParam.getCapabilities() == null
                ? oldBindings : CapabilityConfiguration.normalize(requestParam.getCapabilities());
        Long fallbackId = requestParam.getFallbackServiceId() == null ? llmServiceDO.getFallbackServiceId()
                : requestParam.getFallbackServiceId() > 0 ? requestParam.getFallbackServiceId() : null;
        validateUpdatePlanDelta(tenant.entitlement(), llmServiceDO, oldBindings, bindings, fallbackId, requestParam);
        if (costConfiguration != null
                && (requestParam.getPricing() != null
                || requestParam.getCostLimit() != null
                || requestParam.getCostWarning() != null)) {
            costConfiguration.mergeForEdit(userId, tenantId, serviceId,
                    requestParam.getCostLimit(), requestParam.getCostWarning(), requestParam.getPricing());
        }
        if (fallbackId != null) {
            validateFallback(tenantId, serviceId, fallbackId, bindings);
        }
        String mode = requestParam.getCredentialMode() == null
                ? llmServiceDO.getCredentialMode() : requestParam.getCredentialMode();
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

        boolean nameChanged = requestedName != null && !requestedName.equals(llmServiceDO.getName());
        if (hasServiceFieldUpdate(requestParam)) {
            if (nameChanged && hasActiveNameConflict(tenantId, requestedName, serviceId)) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            doUpdateService(tenantId, serviceId, requestedName, requestParam);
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

        if (requestParam.getCapabilities() != null) {
            replaceCapabilities(serviceId, bindings);
        }
        if (!changedFields.isEmpty()) {
            record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_UPDATED).actor(userId)
                    .target(TenantActivityTargetType.LLM_SERVICE, serviceId,
                            requestedName == null ? llmServiceDO.getName() : requestedName)
                    .detail("changedFields", changedFields)
                    .detail("credentialChanged", StrUtil.isNotBlank(requestParam.getApiKey())));
        }
        if (!returnDetail) {
            return null;
        }
        LlmServiceDO latest = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getDelFlag, 0));
        if (latest == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }
        String plainOverride = StrUtil.isNotBlank(requestParam.getApiKey()) ? requestParam.getApiKey() : null;
        return assembleServiceInfo(latest, plainOverride);
    }

    private boolean isEmptyUpdate(LlmServiceUpdateReqDTO requestParam) {
        return StrUtil.isBlank(requestParam.getName())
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
                && requestParam.getCostLimit() == null
                && requestParam.getCostWarning() == null
                && requestParam.getCapabilities() == null
                && requestParam.getCredentialMode() == null
                && requestParam.getProviderSettings() == null;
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

    private String llmNameLockKey(Long tenantId, String normalizedName) {
        return RedisKeyConstant.LLM_LOCK_KEY + tenantId + ":" + normalizedName.toLowerCase(Locale.ROOT);
    }

    private boolean hasActiveNameConflict(Long tenantId, String normalizedName, Long excludeServiceId) {
        var query = Wrappers.lambdaQuery(LlmServiceDO.class)
                .eq(LlmServiceDO::getTenantId, tenantId)
                .eq(LlmServiceDO::getName, normalizedName)
                .eq(LlmServiceDO::getDelFlag, 0);
        if (excludeServiceId != null) {
            query.ne(LlmServiceDO::getServiceId, excludeServiceId);
        }
        Long dup = llmServiceMapper.selectCount(query);
        return dup != null && dup > 0;
    }

    private boolean isNameDuplicateException(DuplicateKeyException exception,
                                             Long tenantId,
                                             String normalizedName,
                                             Long excludeServiceId) {
        if (containsConstraintName(exception, UK_SERVICE_ID)) {
            return false;
        }
        if (containsConstraintName(exception, UK_TENANT_NAME_DEL)) {
            return true;
        }
        return hasActiveNameConflict(tenantId, normalizedName, excludeServiceId);
    }

    private boolean containsConstraintName(Throwable throwable, String constraintName) {
        Throwable cursor = throwable;
        while (cursor != null) {
            String message = cursor.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains(constraintName)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void warnIfOuterTransactionActive(String operation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            log.warn("检测到外层活跃事务内进入分布式锁路径，请核查调用链锁序: operation={}", operation);
        }
    }

    private void unlockSafely(RLock lock, String lockKey) {
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (RuntimeException ex) {
            log.warn("释放模型名称分布式锁失败: key={}, type={}",
                    sanitizeForLog(lockKey), ex.getClass().getSimpleName(), ex);
        }
    }

    private static String sanitizeForLog(String value) {
        if (value == null) {
            return "null";
        }
        return value.replace('\r', '_').replace('\n', '_');
    }

    /**
     * 仅更新请求中非空的字段。
     */
    private void doUpdateService(Long tenantId, Long serviceId, String requestedName,
                                 LlmServiceUpdateReqDTO requestParam) {
        LambdaUpdateWrapper<LlmServiceDO> updateWrapper = Wrappers.lambdaUpdate(LlmServiceDO.class)
                .eq(LlmServiceDO::getServiceId, serviceId)
                .eq(LlmServiceDO::getTenantId, tenantId);
        if (requestedName != null) {
            updateWrapper.set(LlmServiceDO::getName, requestedName);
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
            if (!"API_KEY".equals(requestParam.getCredentialMode())) {
                updateWrapper.set(LlmServiceDO::getApiKey, null);
            }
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
        int update;
        try {
            update = llmServiceMapper.update(updateWrapper);
        } catch (DuplicateKeyException e) {
            if (requestedName != null && isNameDuplicateException(e, tenantId, requestedName, serviceId)) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_NAME_DUPLICATED);
            }
            throw e;
        }
        if (update < 1) {
            log.error("update LLM service error: tenantId={}, serviceId={}", tenantId, serviceId);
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
        if (llmServiceDO == null) {
            throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
        }
        return assembleServiceInfo(llmServiceDO, null);
    }

    private LlmServiceInfoRespDTO assembleServiceInfo(LlmServiceDO llmServiceDO, String plainApiKeyOverride) {
        Long serviceId = llmServiceDO.getServiceId();
        String createUsername = userDirectory.findActiveUser(llmServiceDO.getCreatedBy())
                .map(UserDirectoryPort.UserProfileView::username)
                .orElse("已注销用户");
        String maskedApiKey;
        if (llmServiceDO.getApiKey() == null) {
            maskedApiKey = null;
        } else if (plainApiKeyOverride != null) {
            maskedApiKey = SensitiveUtil.maskApiKey(plainApiKeyOverride);
        } else {
            maskedApiKey = SensitiveUtil.maskApiKey(aesUtil.decrypt(llmServiceDO.getApiKey()));
        }
        return buildServiceInfoResp(
                llmServiceDO,
                createUsername,
                maskedApiKey,
                getCapabilities(serviceId),
                metadataService.tags(serviceId),
                pricingConfigurationService.current(serviceId));
    }

    private LlmServiceInfoRespDTO buildServiceInfoResp(LlmServiceDO llmServiceDO,
                                                       String createUsername,
                                                       String maskedApiKey,
                                                       List<CapabilityBindingReqDTO> capabilities,
                                                       List<String> tagCodes,
                                                       PricingConfigRespDTO pricing) {
        LlmServiceInfoRespDTO respDTO = new LlmServiceInfoRespDTO();
        // 供应商配置在实体中是 JSON 字符串，跳过自动复制，随后显式解析为 Map。
        BeanUtil.copyProperties(llmServiceDO, respDTO, "providerSettings");
        respDTO.setCreatedByUsername(createUsername);
        respDTO.setApiKey(maskedApiKey);
        respDTO.setProviderSettings(parseSettings(llmServiceDO.getProviderSettings()));
        respDTO.setCapabilities(capabilities);
        respDTO.setTagCodes(tagCodes);
        respDTO.setPricing(pricing);
        return respDTO;
    }

    /** 构造未启用计费的默认定价快照，与 {@link PricingConfigurationService#current(Long)} 契约保持一致。 */
    private static PricingConfigRespDTO disabledPricingSnapshot() {
        PricingConfigRespDTO pricing = new PricingConfigRespDTO();
        pricing.setEnabled(false);
        return pricing;
    }

    /** 复制并归一化响应快照中的能力启用标记，避免透传入参中的 {@code null} 或原地修改请求对象。 */
    private static List<CapabilityBindingReqDTO> copyNormalizedCapabilities(List<CapabilityBindingReqDTO> bindings) {
        if (bindings == null || bindings.isEmpty()) {
            return List.of();
        }
        return bindings.stream().map(binding -> {
            CapabilityBindingReqDTO copy = new CapabilityBindingReqDTO();
            copy.setOperation(binding.getOperation());
            copy.setUpstreamProtocol(binding.getUpstreamProtocol());
            copy.setEnabled(!Boolean.FALSE.equals(binding.getEnabled()));
            return copy;
        }).toList();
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
        // 全局锁序：t_tenant(S) -> 管理员成员核验 -> t_user(S) -> t_llm_service(X)
        tenantAccess.lockActiveTenantForShare(tenantId);
        requireAdminMembership(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        llmServiceMapper.lockByServiceId(tenantId, serviceId);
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
                .eq(LlmServiceDO::getStatus, 1)
                .set(LlmServiceDO::getStatus, 0));
        if (update < 1) {
            LlmServiceDO latest = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, serviceId)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .eq(LlmServiceDO::getDelFlag, 0));
            if (latest == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
            }
            if (Integer.valueOf(0).equals(latest.getStatus())) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_HAS_BEEN_DISABLED);
            }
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
        // 全局锁序：t_tenant(S) -> 管理员成员核验 -> t_user(S) -> t_llm_service(X)
        tenantAccess.lockActiveTenantForShare(tenantId);
        requireAdminMembership(userId, tenantId);
        if (userDirectory.lockActiveUserForShare(userId).isEmpty()) {
            throw new ClientException(UserErrorCodeEnum.USER_ACCOUNT_CLOSED);
        }
        llmServiceMapper.lockByServiceId(tenantId, serviceId);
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
                .eq(LlmServiceDO::getStatus, 0)
                .set(LlmServiceDO::getStatus, 1));
        if (update < 1) {
            LlmServiceDO latest = llmServiceMapper.selectOne(Wrappers.lambdaQuery(LlmServiceDO.class)
                    .eq(LlmServiceDO::getServiceId, serviceId)
                    .eq(LlmServiceDO::getTenantId, tenantId)
                    .eq(LlmServiceDO::getDelFlag, 0));
            if (latest == null) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_SERVICE_IS_NOT_EXIST);
            }
            if (Integer.valueOf(1).equals(latest.getStatus())) {
                throw new ClientException(LlmManageErrorCodeEnum.LLM_HAS_BEEN_ENABLED);
            }
            log.error("enable llm failed: serviceId {}", serviceId);
            throw new ServerException(LlmManageErrorCodeEnum.LLM_ENABLE_FAILED);
        }
        record(tenantId, TenantActivityDraft.of(TenantActivityType.LLM_SERVICE_ENABLED).actor(userId)
                .target(TenantActivityTargetType.LLM_SERVICE, serviceId, llmServiceDO.getName()));
        llmServiceDO.setStatus(1);
        return Boolean.TRUE;
    }

    public LlmServiceRemovePreRespDTO prepareRemoveLlmService(Long userId, Long tenantId, Long serviceId) {
        tenantAccess.requireAdmin(userId, tenantId);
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
        tenantAccess.requireAdmin(userId, tenantId);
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
        if (routeProfileMapper != null) {
            // 同事务清理该服务的智能路由画像覆写，避免软删服务后在 t_llm_service_route_profile 堆积孤儿行。
            routeProfileMapper.delete(Wrappers.lambdaQuery(LlmServiceRouteProfileDO.class)
                    .eq(LlmServiceRouteProfileDO::getTenantId, tenantId)
                    .eq(LlmServiceRouteProfileDO::getServiceId, serviceId));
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

    /** 事务已锁租户后校验成员关系及管理员身份（先 TENANT_NOT_JOINED 后 TENANT_PERMISSION_DENIED）。 */
    private void requireAdminMembership(Long userId, Long tenantId) {
        TenantAccessPort.TenantMembershipSnapshot membership = tenantAccess.requireMembership(userId, tenantId);
        String role = membership == null ? null : membership.role();
        try {
            if (role == null || !RoleEnum.valueOf(role).isAdmin()) {
                throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
            }
        } catch (IllegalArgumentException ex) {
            throw new ClientException(TenantErrorCodeEnum.TENANT_PERMISSION_DENIED);
        }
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

    private void validateAddPlanEntitlements(TenantPlanEntitlement entitlement,
                                             LlmServiceAddReqDTO requestParam,
                                             List<CapabilityBindingReqDTO> bindings) {
        for (CapabilityBindingReqDTO binding : bindings) {
            if (Boolean.FALSE.equals(binding.getEnabled())) {
                continue;
            }
            ModelOperation operation = parseOperation(binding.getOperation());
            UpstreamProtocol protocol = parseProtocol(binding.getUpstreamProtocol());
            LlmPlanPolicy.requireAllowed(entitlement, operation, protocol);
        }
        validateModelRateLimitDelta(entitlement, requestParam.getRpm(), requestParam.getTpm(), null, null);
        validatePeakPricing(entitlement, requestParam.getPricing());
    }

    /** 差量软超限校验：允许保留降级前已存能力/协议/Fallback/限流以完成无关编辑，仅拒绝新增或调高受限项。 */
    private void validateUpdatePlanDelta(TenantPlanEntitlement entitlement,
                                         LlmServiceDO old,
                                         List<CapabilityBindingReqDTO> oldBindings,
                                         List<CapabilityBindingReqDTO> newBindings,
                                         Long nextFallbackId,
                                         LlmServiceUpdateReqDTO requestParam) {
        if (requestParam.getCapabilities() != null) {
            java.util.Set<String> oldEnabledKeys = new java.util.HashSet<>();
            for (CapabilityBindingReqDTO binding : oldBindings) {
                if (!Boolean.FALSE.equals(binding.getEnabled())) {
                    oldEnabledKeys.add(bindingKey(binding));
                }
            }
            for (CapabilityBindingReqDTO binding : newBindings) {
                if (Boolean.FALSE.equals(binding.getEnabled()) || oldEnabledKeys.contains(bindingKey(binding))) {
                    continue;
                }
                LlmPlanPolicy.requireAllowed(entitlement,
                        parseOperation(binding.getOperation()), parseProtocol(binding.getUpstreamProtocol()));
            }
        }
        if (nextFallbackId != null
                && !Objects.equals(nextFallbackId, old.getFallbackServiceId())
                && !entitlement.fallbackEnabled()) {
            throw new ClientException("当前方案不支持配置备用模型降级（Fallback），请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        Integer requestedRpm = requestParam.getRpm() == null ? old.getRateLimitRpm()
                : (requestParam.getRpm() > 0 ? requestParam.getRpm() : null);
        Integer requestedTpm = requestParam.getTpm() == null ? old.getRateLimitTpm()
                : (requestParam.getTpm() > 0 ? requestParam.getTpm() : null);
        validateModelRateLimitDelta(entitlement, requestedRpm, requestedTpm,
                old.getRateLimitRpm(), old.getRateLimitTpm());
        validatePeakPricingDelta(entitlement, old.getTenantId(), old.getServiceId(), requestParam.getPricing());
    }

    private void validateModelRateLimitDelta(TenantPlanEntitlement entitlement,
                                             Integer rpm, Integer tpm,
                                             Integer oldRpm, Integer oldTpm) {
        boolean rpmChanged = !Objects.equals(oldRpm, rpm);
        boolean tpmChanged = !Objects.equals(oldTpm, tpm);
        if ((rpm != null && rpm > 0 && rpmChanged || tpm != null && tpm > 0 && tpmChanged)
                && !entitlement.modelRateLimitEnabled()) {
            throw new ClientException("当前方案不支持配置模型级独立限流，请升级至标准版或尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
        if (rpm != null && rpm > entitlement.maxRpm() && rpmChanged) {
            throw new ClientException("模型 RPM 限流不能超过当前方案上限（" + entitlement.maxRpm() + "）",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
        if (tpm != null && tpm > entitlement.maxTpm() && tpmChanged) {
            throw new ClientException("模型 TPM 限流不能超过当前方案上限（" + entitlement.maxTpm() + "）",
                    TenantPlanErrorCodeEnum.PLAN_RATE_LIMIT_EXCEEDS_CAP);
        }
    }

    private void validatePeakPricing(TenantPlanEntitlement entitlement, PricingConfigReqDTO pricing) {
        if (pricing != null && Boolean.TRUE.equals(pricing.getEnabled())
                && pricing.getPeakPeriods() != null && !pricing.getPeakPeriods().isEmpty()
                && !entitlement.peakPricingEnabled()) {
            throw new ClientException("当前方案不支持高峰/低谷分时段定价，请升级至尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    private void validatePeakPricingDelta(TenantPlanEntitlement entitlement, Long tenantId,
                                          Long serviceId, PricingConfigReqDTO pricing) {
        if (pricing == null || !Boolean.TRUE.equals(pricing.getEnabled())
                || pricing.getPeakPeriods() == null || pricing.getPeakPeriods().isEmpty()
                || entitlement.peakPricingEnabled()) {
            return;
        }
        if (!pricingConfigurationService.preservesExistingPeakPeriods(tenantId, serviceId, pricing)) {
            throw new ClientException("当前方案不支持高峰/低谷分时段定价，请升级至尊享版",
                    TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
        }
    }

    private String bindingKey(CapabilityBindingReqDTO binding) {
        return String.valueOf(binding.getOperation()).toUpperCase(Locale.ROOT)
                + ":" + String.valueOf(binding.getUpstreamProtocol()).toUpperCase(Locale.ROOT);
    }

    private ModelOperation parseOperation(String value) {
        return value == null ? null : ModelOperation.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    private UpstreamProtocol parseProtocol(String value) {
        return value == null ? null : UpstreamProtocol.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    private void record(Long tenantId, TenantActivityDraft draft) {
        activityRecorder.record(tenantId, draft);
    }
}
