package com.yonagi.verse.modules.openapi.domain;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.security.OpenApiScopeEnum;
import com.yonagi.verse.modules.openapi.api.OpenApiErrorCodeEnum;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * OpenAPI 密钥 {@code scopes_json} 与 {@code allowed_tenant_ids_json} 规范化编解码器。
 *
 * <p>集中维护三大安全不变量：创建期输入上界与合法性校验、鉴权期损坏/空数组 Fail-Closed 拒绝、
 * 控制台列表期损坏行容错可吊销。</p>
 */
@Slf4j
public final class OpenApiKeyScopeCodec {

    /** 创建请求允许传入的原始 Scope 条数上限（去重前防参数放大）。 */
    public static final int MAX_RAW_SCOPES = 64;

    /** 单把 OpenAPI 密钥允许绑定的租户白名单上限（保证 JSON 序列化严格小于 VARCHAR(512)）。 */
    public static final int MAX_ALLOWED_TENANTS = 20;

    private static final int MAX_JSON_LENGTH = 512;
    private static final Pattern POSITIVE_LONG_PATTERN = Pattern.compile("^[1-9][0-9]{0,18}$");

    private OpenApiKeyScopeCodec() {
    }

    /**
     * 校验并规范化创建密钥时的权限 Scope 与租户白名单。
     *
     * @param rawScopes           请求传入的 Scope 列表（过渡期可为 {@code null}，不可为空数组）
     * @param rawAllowedTenantIds 请求传入的租户白名单字符串列表（{@code null} 表示不限租户，不可为空数组）
     * @param userActiveTenantIds 当前用户实时有效加入的启用租户集合（仅在 {@code rawAllowedTenantIds != null} 时使用）
     * @return 规范化后的落库与响应结果
     */
    public static EncodedPermissions normalizeAndEncode(List<String> rawScopes,
                                                        List<String> rawAllowedTenantIds,
                                                        Set<Long> userActiveTenantIds) {
        if (rawScopes == null) {
            if (rawAllowedTenantIds != null) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID);
            }
            return new EncodedPermissions(null, null, null, null, true);
        }

        if (rawScopes.isEmpty() || rawScopes.size() > MAX_RAW_SCOPES) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID);
        }
        EnumSet<OpenApiScopeEnum> scopeSet = EnumSet.noneOf(OpenApiScopeEnum.class);
        for (String raw : rawScopes) {
            if (raw == null || raw.isBlank()) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID);
            }
            OpenApiScopeEnum parsed = OpenApiScopeEnum.fromCode(raw.trim());
            if (parsed == null) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID);
            }
            scopeSet.add(parsed);
        }
        List<String> canonicalScopes = scopeSet.stream().map(OpenApiScopeEnum::code).toList();
        String scopesJson = JSON.toJSONString(canonicalScopes);
        if (scopesJson.length() > MAX_JSON_LENGTH) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_SCOPES_INVALID);
        }

        if (rawAllowedTenantIds == null) {
            return new EncodedPermissions(scopesJson, null, canonicalScopes, null, false);
        }
        if (rawAllowedTenantIds.isEmpty() || rawAllowedTenantIds.size() > MAX_ALLOWED_TENANTS) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID);
        }
        TreeSet<Long> sortedTenantIds = new TreeSet<>();
        for (String rawTenantId : rawAllowedTenantIds) {
            Long tenantId = parsePositiveLong(rawTenantId);
            if (tenantId == null) {
                throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID);
            }
            sortedTenantIds.add(tenantId);
        }
        if (userActiveTenantIds == null || !userActiveTenantIds.containsAll(sortedTenantIds)) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID);
        }

        List<Long> canonicalTenantLongs = new ArrayList<>(sortedTenantIds);
        String allowedTenantIdsJson = JSON.toJSONString(canonicalTenantLongs);
        if (allowedTenantIdsJson.length() > MAX_JSON_LENGTH) {
            throw new ClientException(OpenApiErrorCodeEnum.OPENAPI_KEY_TENANT_ALLOWLIST_INVALID);
        }
        List<String> canonicalTenantStrings = canonicalTenantLongs.stream().map(String::valueOf).toList();
        return new EncodedPermissions(scopesJson, allowedTenantIdsJson, canonicalScopes, canonicalTenantStrings, false);
    }

    /**
     * 鉴权链路严格反序列化（Fail-Closed）：凡遇损坏 JSON、空数组、未知 Scope、非正整数租户 ID
     * 或非法混合态（{@code scopes_json == null && allowed_tenant_ids_json != null}），一律返回 {@link Optional#empty()}。
     *
     * @param scopesJson           数据库 {@code scopes_json}
     * @param allowedTenantIdsJson 数据库 {@code allowed_tenant_ids_json}
     * @return 解析结果，失败返回空
     */
    public static Optional<DecodedAuthPermissions> decodeForAuth(String scopesJson, String allowedTenantIdsJson) {
        return parseStrict(scopesJson, allowedTenantIdsJson).map(parsed -> {
            if (parsed.legacyFullAccess()) {
                return new DecodedAuthPermissions(true, null, null);
            }
            Set<String> scopeCodes = Set.copyOf(parsed.scopes().stream().map(OpenApiScopeEnum::code).toList());
            Set<Long> allowedTenants = parsed.allowedTenantIds() == null
                    ? null
                    : Set.copyOf(parsed.allowedTenantIds());
            return new DecodedAuthPermissions(false, scopeCodes, allowedTenants);
        });
    }

    /**
     * 密钥自检视图严格反序列化（Fail-Closed）：单次解析并校验权限 JSON，
     * 损坏、空数组或非法混合态一律返回 {@link Optional#empty()}，合法时直接返回规范有序视图。
     *
     * @param scopesJson           数据库 {@code scopes_json}
     * @param allowedTenantIdsJson 数据库 {@code allowed_tenant_ids_json}
     * @return 规范化展示权限摘要，失败返回空
     */
    public static Optional<DecodedViewPermissions> decodeStrictForView(String scopesJson,
                                                                       String allowedTenantIdsJson) {
        return parseStrict(scopesJson, allowedTenantIdsJson).map(parsed -> {
            if (parsed.legacyFullAccess()) {
                return new DecodedViewPermissions(true, null, null);
            }
            List<String> scopes = parsed.scopes().stream().map(OpenApiScopeEnum::code).toList();
            List<String> tenants = parsed.allowedTenantIds() == null
                    ? null
                    : parsed.allowedTenantIds().stream().map(String::valueOf).toList();
            return new DecodedViewPermissions(false, scopes, tenants);
        });
    }

    private static Optional<ParsedPermissions> parseStrict(String scopesJson, String allowedTenantIdsJson) {
        if (scopesJson == null) {
            if (allowedTenantIdsJson != null) {
                return Optional.empty();
            }
            return Optional.of(new ParsedPermissions(true, null, null));
        }

        Optional<EnumSet<OpenApiScopeEnum>> parsedScopes = parseScopesJson(scopesJson);
        if (parsedScopes.isEmpty()) {
            return Optional.empty();
        }

        if (allowedTenantIdsJson == null) {
            return Optional.of(new ParsedPermissions(false, parsedScopes.get(), null));
        }
        Optional<TreeSet<Long>> parsedTenants = parseAllowedTenantIdsJson(allowedTenantIdsJson);
        if (parsedTenants.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new ParsedPermissions(false, parsedScopes.get(), parsedTenants.get()));
    }

    private record ParsedPermissions(
            boolean legacyFullAccess,
            EnumSet<OpenApiScopeEnum> scopes,
            TreeSet<Long> allowedTenantIds) {
    }

    /**
     * 控制台列表与元数据展示用反序列化（容错）：损坏行记录 {@code ERROR} 日志并降级展示为空权限受限态，
     * 避免锁死密钥列表页导致用户无法吊销损坏密钥。
     *
     * @param scopesJson           数据库 {@code scopes_json}
     * @param allowedTenantIdsJson 数据库 {@code allowed_tenant_ids_json}
     * @param openApiKeyId         密钥业务 ID（用于日志定位）
     * @return 展示视图权限摘要
     */
    public static DecodedViewPermissions decodeForView(String scopesJson,
                                                       String allowedTenantIdsJson,
                                                       Long openApiKeyId) {
        if (scopesJson == null && allowedTenantIdsJson == null) {
            return new DecodedViewPermissions(true, null, null);
        }
        Optional<EnumSet<OpenApiScopeEnum>> parsedScopes = scopesJson == null
                ? Optional.empty()
                : parseScopesJson(scopesJson);
        Optional<TreeSet<Long>> parsedTenants = allowedTenantIdsJson == null
                ? Optional.of(new TreeSet<>())
                : parseAllowedTenantIdsJson(allowedTenantIdsJson);
        if (parsedScopes.isEmpty() || parsedTenants.isEmpty()) {
            log.error("[openapi-key] 检测到损坏的密钥权限 JSON，控制台列表已降级展示为空权限以便吊销: keyId={}",
                    openApiKeyId);
            return new DecodedViewPermissions(false, List.of(), null);
        }
        List<String> scopes = parsedScopes.get().stream().map(OpenApiScopeEnum::code).toList();
        List<String> tenants = allowedTenantIdsJson == null
                ? null
                : parsedTenants.get().stream().map(String::valueOf).toList();
        return new DecodedViewPermissions(false, scopes, tenants);
    }

    private static Optional<EnumSet<OpenApiScopeEnum>> parseScopesJson(String json) {
        try {
            Object parsed = JSON.parse(json);
            if (!(parsed instanceof JSONArray array) || array.isEmpty()) {
                return Optional.empty();
            }
            EnumSet<OpenApiScopeEnum> result = EnumSet.noneOf(OpenApiScopeEnum.class);
            for (Object element : array) {
                if (!(element instanceof String code)) {
                    return Optional.empty();
                }
                OpenApiScopeEnum scope = OpenApiScopeEnum.fromCode(code);
                if (scope == null) {
                    return Optional.empty();
                }
                result.add(scope);
            }
            return result.isEmpty() ? Optional.empty() : Optional.of(result);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static Optional<TreeSet<Long>> parseAllowedTenantIdsJson(String json) {
        try {
            Object parsed = JSON.parse(json);
            if (!(parsed instanceof JSONArray array) || array.isEmpty() || array.size() > MAX_ALLOWED_TENANTS) {
                return Optional.empty();
            }
            TreeSet<Long> result = new TreeSet<>();
            for (Object element : array) {
                Long id = extractExactPositiveLong(element);
                if (id == null) {
                    return Optional.empty();
                }
                result.add(id);
            }
            return result.isEmpty() ? Optional.empty() : Optional.of(result);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static Long extractExactPositiveLong(Object element) {
        if (element instanceof Long value) {
            return value > 0L ? value : null;
        }
        if (element instanceof Integer value) {
            return value > 0 ? value.longValue() : null;
        }
        if (element instanceof String text) {
            return parsePositiveLong(text);
        }
        return null;
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!POSITIVE_LONG_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            return value > 0L ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 创建密钥时规范化后的权限落库与回显结果。 */
    public record EncodedPermissions(
            /** 落库 {@code scopes_json}（历史兼容模式为 null）。 */ String scopesJson,
            /** 落库 {@code allowed_tenant_ids_json}（不限租户为 null）。 */ String allowedTenantIdsJson,
            /** 规范化有序 Scope 列表（历史兼容模式为 null）。 */ List<String> scopes,
            /** 规范化升序字符串租户 ID 列表（不限租户为 null）。 */ List<String> allowedTenantIds,
            /** 是否为存量兼容全权模式。 */ boolean legacyFullAccess) {
    }

    /** 鉴权期反序列化出的不可变权限上下文。 */
    public record DecodedAuthPermissions(
            /** 是否为存量全权密钥（仅双 NULL 时为 true）。 */ boolean legacyFullAccess,
            /** 授权 Scope 集合（存量全权为 null）。 */ Set<String> scopes,
            /** 租户白名单集合（不限租户为 null）。 */ Set<Long> allowedTenantIds) {
    }

    /** 控制台展示期反序列化出的权限摘要。 */
    public record DecodedViewPermissions(
            /** 是否为存量全权密钥。 */ boolean legacyFullAccess,
            /** 有序 Scope 列表（存量全权为 null；损坏行为空列表）。 */ List<String> scopes,
            /** 升序字符串租户 ID 白名单（不限租户或损坏行为 null）。 */ List<String> allowedTenantIds) {
    }
}
