package com.yonagi.verse.modules.openapi.domain;

import com.yonagi.verse.common.security.OpenApiPaths;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * OpenAPI 密钥高熵生成器与脱敏掩码工具。
 *
 * <p>格式固定为 {@code vok_<64位小写十六进制>}（256-bit 密码学随机熵，总长 68 字符），
 * 与现有 LLM 推理密钥 {@code sk_} 前缀严格隔离。</p>
 */
@Component
public class OpenApiKeyGenerator {

    private static final int RANDOM_BYTES_LENGTH = 32;
    private static final int DISPLAY_PREFIX_LENGTH = 10;
    private static final int DISPLAY_SUFFIX_LENGTH = 4;
    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private static final Pattern FORMAT_PATTERN = Pattern.compile("^vok_[0-9a-f]{64}$");

    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * 生成一把全新高熵 OpenAPI 明文密钥。
     *
     * @return 明文密钥，仅在创建响应中返回一次
     */
    public String generate() {
        byte[] bytes = new byte[RANDOM_BYTES_LENGTH];
        secureRandom.nextBytes(bytes);
        return OpenApiPaths.KEY_TOKEN_PREFIX + HEX_FORMAT.formatHex(bytes);
    }

    /** 提取明文前 10 位用于列表脱敏前缀（如 {@code vok_a1b2c3}）。 */
    public String extractPrefix(String rawKey) {
        return rawKey.substring(0, DISPLAY_PREFIX_LENGTH);
    }

    /** 提取明文末 4 位用于区分多把密钥。 */
    public String extractSuffix(String rawKey) {
        return rawKey.substring(rawKey.length() - DISPLAY_SUFFIX_LENGTH);
    }

    /** 拼装前端与接口统一展示的脱敏掩码（如 {@code vok_a1b2c3...9f0e}）。 */
    public String mask(String keyPrefix, String keySuffix) {
        return keyPrefix + "..." + keySuffix;
    }

    /** 校验原始字符串是否符合 {@code vok_<64hex>} 格式。 */
    public boolean isValidFormat(String rawKey) {
        return rawKey != null && FORMAT_PATTERN.matcher(rawKey).matches();
    }
}
