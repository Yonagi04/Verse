package com.yonagi.verse.modules.llm.service;

import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.domain.CredentialMode;
import com.yonagi.verse.modules.llm.web.dto.CapabilityBindingReqDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityConfigurationTest {
    @ParameterizedTest
    @ValueSource(strings = {"1.0", "1e0", "2147483647.0"})
    void playgroundTokenCapabilityKeepsExactMathematicalIntegers(String value) {
        assertEquals(CredentialMode.API_KEY, CapabilityConfiguration.validate(
                "custom", "API_KEY", "https://example.invalid", "secret",
                Map.of("playground", "{\"maxTokens\":" + value + "}"),
                List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"))));
    }

    @Test
    void playgroundTokenCapabilityRejectsHighPrecisionFraction() {
        ClientException error = assertThrows(ClientException.class, () -> CapabilityConfiguration.validate(
                "custom", "API_KEY", "https://example.invalid", "secret",
                Map.of("playground", "{\"maxTokens\":1.00000000000000000001}"),
                List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"))));
        assertEquals(com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum.LLM_CAPABILITY_INVALID.code(),
                error.getErrorCode());
    }

    private CapabilityBindingReqDTO binding(String operation, String protocol) {
        CapabilityBindingReqDTO result = new CapabilityBindingReqDTO();
        result.setOperation(operation);
        result.setUpstreamProtocol(protocol);
        return result;
    }

    @Test
    void customSupplierMayUseExplicitOpenAiCompatibility() {
        var bindings = List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"),
                binding("EMBEDDINGS", "OPENAI_COMPAT"));
        assertEquals(CredentialMode.API_KEY, CapabilityConfiguration.validate("my-custom-host",
                null, "https://example.invalid/v1", "secret", Map.of(), bindings));
    }

    @Test
    void customAndRemainingEnumeratedSuppliersCannotSelectNativeProtocols() {
        var nativeChat = List.of(binding("CHAT_COMPLETIONS", "ANTHROPIC_MESSAGES"));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("my-custom-host",
                null, "https://example.invalid", "secret", Map.of(), nativeChat));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("mistral",
                null, "https://example.invalid", "secret", Map.of(), nativeChat));
    }

    @Test
    void azureDeploymentNeedsVersionAndDeployment() {
        var bindings = List.of(binding("CHAT_COMPLETIONS", "AZURE_OPENAI_DEPLOYMENT"));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("azure", "API_KEY",
                "https://azure.example.invalid", "secret", Map.of("deployment", "gpt"), bindings));
        assertEquals(CredentialMode.API_KEY, CapabilityConfiguration.validate("azure", "API_KEY",
                "https://azure.example.invalid", "secret",
                Map.of("deployment", "gpt", "apiVersion", "2024-10-21"), bindings));
    }

    @Test
    void bedrockAndOllamaUseDedicatedCredentialModes() {
        var bedrock = List.of(binding("CHAT_COMPLETIONS", "BEDROCK_CONVERSE"));
        assertEquals(CredentialMode.AWS_CHAIN, CapabilityConfiguration.validate("bedrock", "AWS_CHAIN",
                null, null, Map.of("region", "us-east-1"), bedrock));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("bedrock", "AWS_CHAIN",
                null, null, Map.of(), bedrock));
        var ollama = List.of(binding("CHAT_COMPLETIONS", "OLLAMA_NATIVE"));
        assertEquals(CredentialMode.NONE, CapabilityConfiguration.validate("ollama", "NONE",
                "http://localhost:11434", null, Map.of(), ollama));
    }

    @Test
    void explicitPlaygroundCapabilitiesKeepProviderSettingsContractAndRejectUnsafeFields() {
        var bindings = List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"));
        assertEquals(CredentialMode.API_KEY, CapabilityConfiguration.validate("custom", "API_KEY", "https://example.invalid", "secret",
                Map.of("playground", "{\"temperature\":{\"min\":0,\"max\":2},\"maxTokens\":4096}"), bindings));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("custom", "API_KEY", "https://example.invalid", "secret",
                Map.of("playground", "{\"apiKey\":\"injected\"}"), bindings));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("custom", "API_KEY", "https://example.invalid", "secret",
                Map.of("playground", "{\"temperature\":{\"min\":2,\"max\":1}}"), bindings));
    }

    @Test
    void playgroundRangeAcceptsLegacyJsonStringAndNumericBoundaries() {
        String settings = """
                {"system":false,"temperature":{"min":0,"max":2},"topP":"{\\"min\\":0,\\"max\\":1}"}
                """;
        assertEquals(CredentialMode.API_KEY, CapabilityConfiguration.validate("custom", "API_KEY",
                "https://example.invalid", "secret", Map.of("playground", settings),
                List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"system\":null}", "{\"maxTokens\":\"1\"}", "{\"topP\":{\"min\":0}}",
            "{\"temperature\":{\"min\":0,\"max\":1,\"other\":0}}"})
    void playgroundCapabilitiesRejectNullWrongTypesAndUnexpectedRangeFields(String settings) {
        ClientException error = assertThrows(ClientException.class, () -> CapabilityConfiguration.validate(
                "custom", "API_KEY", "https://example.invalid", "secret", Map.of("playground", settings),
                List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"))));
        assertEquals(com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum.LLM_CAPABILITY_INVALID.code(),
                error.getErrorCode());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"[]", "{}{}", "{\"maxTokens\":", "{\"topP\":null}",
            "{\"topP\":\"{}{}\"}", "{\"topP\":\"{\\\"min\\\":0,\\\"max\\\":1}{}\"}",
            "{\"topP\":{\"min\":-0.1,\"max\":1}}", "{\"temperature\":{\"min\":0,\"max\":2.1}}",
            "{\"temperature\":{\"min\":0,\"max\":1e400}}"})
    void rejectsMalformedSettingsAndValuesOutsideCapabilityRanges(String settings) {
        ClientException error = assertThrows(ClientException.class, () -> CapabilityConfiguration.validate(
                "custom", "API_KEY", "https://example.invalid", "secret",
                Collections.singletonMap("playground", settings),
                List.of(binding("CHAT_COMPLETIONS", "OPENAI_COMPAT"))));

        assertEquals(com.yonagi.verse.modules.llm.api.LlmManageErrorCodeEnum.LLM_CAPABILITY_INVALID.code(),
                error.getErrorCode());
    }

    @Test
    void invalidOperationAndRerankCompatibilityAreRejected() {
        assertThrows(ClientException.class, () -> CapabilityConfiguration.normalize(
                List.of(binding("BOGUS", "OPENAI_COMPAT"))));
        assertThrows(ClientException.class, () -> CapabilityConfiguration.validate("openrouter", null,
                "https://example.invalid", "secret", Map.of(),
                List.of(binding("RERANK", "OPENAI_COMPAT"))));
    }
}
