package com.yonagi.verse.common.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link ProductionSecretGuard} 在各类 Profile 组合下执行 Fail-Closed 策略，
 * 拦截所有非本地开发/测试环境的仓库公开示例密钥与缺失必填密钥。
 */
class ProductionSecretGuardTest {

    private static final String SAFE_JWT = "custom-production-jwt-secret-with-more-than-32-bytes";
    private static final String SAFE_AES = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String SAFE_PEPPER = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String SAFE_CONFIRM = "custom-production-confirmation-secret-with-32-bytes";

    private static final String EXAMPLE_JWT = "your-256-bit-secret-key-change-in-production";
    private static final String EXAMPLE_AES = "8EbY4aJDfFyuf2Vg1on5tQQvZZst+uy0p3evu04CvJc=";
    private static final String EXAMPLE_PEPPER = "kCtFFuFhJn+V8SGqCiXlJg==";
    private static final String EXAMPLE_CONFIRM = "QxPFBm2jWlByl7VoBOFZq-GJoNuuBZZD3K2VgU8Rqx0";

    @ParameterizedTest
    @MethodSource("nonLocalProfiles")
    void rejectsKnownExampleAndBlankSecretsOutsidePureLocalDevOrTest(List<String> activeProfiles) {
        MockEnvironment env = environment(activeProfiles);

        IllegalStateException jwtEx = assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, EXAMPLE_JWT, SAFE_AES, SAFE_PEPPER, "").afterPropertiesSet());
        assertTrue(jwtEx.getMessage().contains("verse.security.jwt.secret"));
        assertFalse(jwtEx.getMessage().contains(EXAMPLE_JWT));

        IllegalStateException paddedJwtEx = assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, " " + EXAMPLE_JWT + " ", SAFE_AES, SAFE_PEPPER, "")
                        .afterPropertiesSet());
        assertTrue(paddedJwtEx.getMessage().contains("verse.security.jwt.secret"));

        IllegalStateException aesEx = assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, SAFE_JWT, EXAMPLE_AES, SAFE_PEPPER, "").afterPropertiesSet());
        assertTrue(aesEx.getMessage().contains("verse.security.encryption.aes-key"));
        assertFalse(aesEx.getMessage().contains(EXAMPLE_AES));

        IllegalStateException pepperEx = assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, SAFE_JWT, SAFE_AES, EXAMPLE_PEPPER, "").afterPropertiesSet());
        assertTrue(pepperEx.getMessage().contains("verse.security.encryption.hash-pepper"));
        assertFalse(pepperEx.getMessage().contains(EXAMPLE_PEPPER));

        IllegalStateException confirmEx = assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, SAFE_JWT, SAFE_AES, SAFE_PEPPER, EXAMPLE_CONFIRM)
                        .afterPropertiesSet());
        assertTrue(confirmEx.getMessage().contains("verse.security.tenant-settings-confirmation.secret"));
        assertFalse(confirmEx.getMessage().contains(EXAMPLE_CONFIRM));

        assertThrows(IllegalStateException.class,
                () -> new ProductionSecretGuard(env, "  ", SAFE_AES, SAFE_PEPPER, "").afterPropertiesSet());
        assertDoesNotThrow(
                () -> new ProductionSecretGuard(env, SAFE_JWT, SAFE_AES, SAFE_PEPPER, "").afterPropertiesSet());
        assertDoesNotThrow(
                () -> new ProductionSecretGuard(env, SAFE_JWT, SAFE_AES, SAFE_PEPPER, SAFE_CONFIRM)
                        .afterPropertiesSet());
    }

    @ParameterizedTest
    @MethodSource("localDevAndTestProfiles")
    void allowsRepositoryExampleSecretsForPureLocalDevOrTestProfiles(List<String> activeProfiles) {
        MockEnvironment env = environment(activeProfiles);

        assertDoesNotThrow(() -> new ProductionSecretGuard(
                env, EXAMPLE_JWT, EXAMPLE_AES, EXAMPLE_PEPPER, EXAMPLE_CONFIRM).afterPropertiesSet());
    }

    @Test
    void rejectsMixedDevAndProdProfilesFailClosed() {
        MockEnvironment env = environment(List.of("dev", "messaging-dev", "prod"));

        assertThrows(IllegalStateException.class, () -> new ProductionSecretGuard(
                env, EXAMPLE_JWT, SAFE_AES, SAFE_PEPPER, "").afterPropertiesSet());
    }

    private static Stream<List<String>> nonLocalProfiles() {
        return Stream.of(
                List.of(),
                List.of("prod"),
                List.of("prod", "messaging-prod"),
                List.of("staging"),
                List.of("dev", "prod")
        );
    }

    private static Stream<List<String>> localDevAndTestProfiles() {
        return Stream.of(
                List.of("dev"),
                List.of("dev", "messaging-dev"),
                List.of("test"),
                List.of("test", "messaging-dev")
        );
    }

    private static MockEnvironment environment(List<String> profiles) {
        MockEnvironment env = new MockEnvironment();
        if (!profiles.isEmpty()) {
            env.setActiveProfiles(profiles.toArray(String[]::new));
        }
        return env;
    }
}
