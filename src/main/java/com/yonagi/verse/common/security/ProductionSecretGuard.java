package com.yonagi.verse.common.security;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * 生产/非本地环境安全密钥 Fail-Closed 启动守卫。
 *
 * <p>仅当活跃 Profile 非空且全部属于本地开发/测试 Profile（{@code dev}、{@code test}、
 * {@code messaging-dev}）时放行仓库示例密钥；其余任意部署环境（含无 Profile 默认启动、
 * {@code prod}、{@code staging} 或 {@code dev,prod} 混配）检测到已知仓库示例密钥摘要即拒绝启动。</p>
 */
@Component
public class ProductionSecretGuard implements InitializingBean {

    private static final Set<String> LOCAL_ONLY_PROFILES = Set.of("dev", "test", "messaging-dev");

    /** 仓库历史与 application-dev.yml 公开示例密钥的 SHA-256 摘要，避免在 Java 源码重复硬编码明文。 */
    private static final Set<String> KNOWN_EXAMPLE_SECRET_DIGESTS = Set.of(
            "fce25e2745396824cbed94b0bf44c31dd57c0f87c0bbd6c64f7b6dc25a4b8e0e",
            "9a9da1653ef83e4a100109b01b398aa763de93de9f8dce7c3412cceb54e85d75",
            "37246f3eb3382ef4e24f9b206156f6d115edb04d3693c218c19dcda95bc3f344",
            "d74587c7243b1abd74b9e4f0448510b79a8d0e5bc0e7d823d0841c781f5866c5"
    );

    private final Environment environment;
    private final String jwtSecret;
    private final String aesKey;
    private final String hashPepper;
    private final String confirmationSecret;

    public ProductionSecretGuard(
            Environment environment,
            @Value("${verse.security.jwt.secret:}") String jwtSecret,
            @Value("${verse.security.encryption.aes-key:}") String aesKey,
            @Value("${verse.security.encryption.hash-pepper:}") String hashPepper,
            @Value("${verse.security.tenant-settings-confirmation.secret:}") String confirmationSecret) {
        this.environment = environment;
        this.jwtSecret = jwtSecret;
        this.aesKey = aesKey;
        this.hashPepper = hashPepper;
        this.confirmationSecret = confirmationSecret;
    }

    @Override
    public void afterPropertiesSet() {
        if (isLocalDevOrTestOnly(environment)) {
            return;
        }
        requireNonExampleSecret("verse.security.jwt.secret", jwtSecret, true);
        requireNonExampleSecret("verse.security.encryption.aes-key", aesKey, true);
        requireNonExampleSecret("verse.security.encryption.hash-pepper", hashPepper, true);
        requireNonExampleSecret("verse.security.tenant-settings-confirmation.secret", confirmationSecret, false);
    }

    private boolean isLocalDevOrTestOnly(Environment env) {
        String[] activeProfiles = env.getActiveProfiles();
        if (activeProfiles.length == 0) {
            return false;
        }
        for (String profile : activeProfiles) {
            if (profile == null || !LOCAL_ONLY_PROFILES.contains(profile.trim().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private void requireNonExampleSecret(String propertyKey, String value, boolean required) {
        if (value == null || value.isBlank()) {
            if (required) {
                throw new IllegalStateException("非 dev/test 环境必须配置安全密钥: " + propertyKey);
            }
            return;
        }
        if (matchesKnownExample(value) || matchesKnownExample(value.trim())) {
            throw new IllegalStateException("禁止在非 dev/test 环境使用仓库公开示例密钥: " + propertyKey);
        }
    }

    private boolean matchesKnownExample(String candidate) {
        return KNOWN_EXAMPLE_SECRET_DIGESTS.contains(sha256Hex(candidate));
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
