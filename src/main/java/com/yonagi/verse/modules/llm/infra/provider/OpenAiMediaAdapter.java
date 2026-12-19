package com.yonagi.verse.modules.llm.infra.provider;

import com.yonagi.verse.modules.llm.infra.config.LlmHttpClientConfig;
import com.yonagi.verse.modules.llm.service.ForwardContext;
import com.yonagi.verse.modules.llm.service.UpstreamErrors;
import com.yonagi.verse.modules.llm.service.UpstreamResponseBody;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** OpenAI 兼容及 Azure 的有界音频传输。 */
public class OpenAiMediaAdapter implements ProviderAdapter, MediaOperationAdapter, AdapterRegistration {
    @Value("${verse.llm.media.max-upload-bytes:26214400}")
    private int maxUploadBytes = 25 * 1024 * 1024;
    @Value("${verse.llm.media.max-output-bytes:26214400}")
    private int maxOutputBytes = 25 * 1024 * 1024;
    private final ModelOperation operation;
    private final UpstreamProtocol protocol;
    private final RestClient client;

    public OpenAiMediaAdapter(ModelOperation operation, UpstreamProtocol protocol, RestClient client) {
        this.operation = operation;
        this.protocol = protocol;
        this.client = client;
    }

    @Override public ModelOperation operation() { return operation; }
    @Override public UpstreamProtocol protocol() { return protocol; }
    @Override public String provider() { return protocol == UpstreamProtocol.OPENAI_COMPAT ? null : "azure"; }
    @Override public String forward(ForwardContext context) { throw unsupported(); }
    @Override public Flux<ServerSentEvent<String>> stream(ForwardContext context) { return Flux.error(unsupported()); }

    @Override public AdapterExchange.Result invoke(ForwardContext context, AdapterExchange.Request request) {
        if (request.operation() != operation) throw unsupported();
        return operation == ModelOperation.TRANSCRIPTION
                ? transcribe(context, request) : speech(context, request);
    }

    private AdapterExchange.Result transcribe(ForwardContext context, AdapterExchange.Request request) {
        if (!(request instanceof AdapterExchange.MultipartRequest multipart)) throw unsupported();
        byte[] file = multipart.file();
        int effectiveUploadMax = effectiveLimit(maxUploadBytes, context.getMaxUploadBytes());
        if (file.length == 0 || file.length > effectiveUploadMax) {
            if (context.getMaxUploadBytes() != null && file.length > context.getMaxUploadBytes() && file.length <= maxUploadBytes) {
                throw new ClientException("音频上传大小超出当前方案上限（" + (context.getMaxUploadBytes() / (1024 * 1024)) + " MB），请升级方案",
                        TenantPlanErrorCodeEnum.PLAN_MULTIMODAL_PAYLOAD_EXCEEDED);
            }
            throw new ClientException(LlmForwardErrorCodeEnum.REQUEST_TOO_LARGE);
        }
        String mime = multipart.fileType().toString();
        if (!Set.of("audio/mpeg", "audio/mp3", "audio/mp4", "audio/wav", "audio/x-wav",
                "audio/webm", "audio/ogg", "audio/flac", "audio/x-m4a").contains(mime)) throw unsupported();
        String format = multipart.fields().getOrDefault("response_format", "json");
        if (!Set.of("json", "text", "srt", "vtt", "verbose_json").contains(format)) throw unsupported();
        if (!Set.of("response_format", "language", "prompt", "temperature").containsAll(multipart.fields().keySet())) {
            throw unsupported();
        }
        ByteArrayResource resource = new ByteArrayResource(file) {
            @Override public String getFilename() { return multipart.filename() == null ? "audio" : multipart.filename(); }
        };
        HttpHeaders fileHeaders = new HttpHeaders();
        fileHeaders.setContentType(multipart.fileType());
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        parts.add("model", model(context));
        parts.add("file", new HttpEntity<>(resource, fileHeaders));
        multipart.fields().forEach(parts::add);
        RestClient.RequestBodySpec outbound = client.post().uri(url(context)).contentType(MediaType.MULTIPART_FORM_DATA);
        outbound = withApiKeyHeader(outbound, context);
        byte[] bytes = read(outbound.body(parts), effectiveLimit(maxOutputBytes, context.getMaxOutputBytes()));
        MediaType resultType = switch (format) {
            case "json", "verbose_json" -> MediaType.APPLICATION_JSON;
            case "vtt" -> MediaType.parseMediaType("text/vtt");
            case "srt" -> MediaType.parseMediaType("application/x-subrip");
            default -> MediaType.TEXT_PLAIN;
        };
        try {
            JSONObject json = null;
            if (MediaType.APPLICATION_JSON.equals(resultType)) {
                try { json = JSON.parseObject(bytes); }
                catch (RuntimeException ignored) { throw UpstreamErrors.from(502, null); }
            }
            Long duration = json == null || json.getDouble("duration") == null ? null
                    : Math.round(json.getDouble("duration") * 1000);
            AdapterExchange.UsageEvidence usage = new AdapterExchange.UsageEvidence(null, null, null,
                    null, duration, null, json == null ? null : json.getJSONObject("usage"));
            return new AdapterExchange.BinaryResult(bytes, resultType, usage, 200,
                    Map.of("filename", multipart.filename() == null ? "audio" : multipart.filename(),
                            "mime", mime, "bytes", String.valueOf(file.length)));
        } catch (RuntimeException error) {
            throw UpstreamErrors.responseFailure(error);
        }
    }

    private AdapterExchange.Result speech(ForwardContext context, AdapterExchange.Request request) {
        if (!(request instanceof AdapterExchange.JsonRequest jsonRequest)) throw unsupported();
        JSONObject body = JSON.parseObject(JSON.toJSONString(jsonRequest.body()));
        if (!Set.of("model", "input", "voice", "response_format", "speed", "instructions").containsAll(body.keySet())
                || body.getString("input") == null || body.getString("input").isBlank()
                || body.getString("voice") == null || body.getString("voice").isBlank()) throw unsupported();
        String format = body.getString("response_format");
        if (format == null) format = "mp3";
        MediaType type = switch (format) {
            case "mp3" -> MediaType.parseMediaType("audio/mpeg");
            case "opus" -> MediaType.parseMediaType("audio/opus");
            case "aac" -> MediaType.parseMediaType("audio/aac");
            case "flac" -> MediaType.parseMediaType("audio/flac");
            case "wav" -> MediaType.parseMediaType("audio/wav");
            case "pcm" -> MediaType.parseMediaType("audio/pcm");
            default -> throw unsupported();
        };
        body.put("model", model(context));
        byte[] bytes = read(withApiKeyHeader(client.post().uri(url(context)).contentType(MediaType.APPLICATION_JSON), context)
                .body(JSON.toJSONString(body)), effectiveLimit(maxOutputBytes, context.getMaxOutputBytes()));
        return new AdapterExchange.BinaryResult(bytes, type, AdapterExchange.UsageEvidence.unknown(),
                200, Map.of("format", format, "bytes", String.valueOf(bytes.length)));
    }

    private RestClient.RequestBodySpec withApiKeyHeader(RestClient.RequestBodySpec request, ForwardContext context) {
        return request.header(protocol == UpstreamProtocol.OPENAI_COMPAT
                        ? HttpHeaders.AUTHORIZATION : "api-key",
                protocol == UpstreamProtocol.OPENAI_COMPAT ? "Bearer " + context.getApiKey() : context.getApiKey());
    }

    private String model(ForwardContext context) {
        if (protocol != UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT) return context.getModelName();
        JSONObject settings = JSON.parseObject(context.getProviderSettings());
        return settings.getString("deployment");
    }

    private String url(ForwardContext context) {
        String base = context.getApiUrl().replaceAll("/+$", "");
        String path = operation == ModelOperation.SPEECH ? "/audio/speech" : "/audio/transcriptions";
        if (protocol == UpstreamProtocol.OPENAI_COMPAT) return base + path;
        if (protocol == UpstreamProtocol.AZURE_OPENAI_V1) {
            return (base.endsWith("/openai/v1") ? base : base + "/openai/v1") + path;
        }
        JSONObject settings = JSON.parseObject(context.getProviderSettings());
        if (settings == null || settings.getString("deployment") == null
                || settings.getString("apiVersion") == null) throw unsupported();
        return base + "/openai/deployments/" + settings.getString("deployment") + path
                + "?api-version=" + settings.getString("apiVersion");
    }

    private byte[] read(RestClient.RequestHeadersSpec<?> request, int outputLimit) {
        try {
            return request.exchange((outbound, response) -> {
                HttpStatusCode status = response.getStatusCode();
                if (!status.is2xxSuccessful()) {
                    byte[] limited = response.getBody().readNBytes(1024);
                    throw UpstreamErrors.from(status.value(), new String(limited, java.nio.charset.StandardCharsets.UTF_8));
                }
                return UpstreamResponseBody.read(response.getBody(), outputLimit);
            });
        } catch (ResourceAccessException e) {
            throw UpstreamErrors.transport(e);
        }
    }

    private int effectiveLimit(int globalLimit, Integer planLimit) {
        if (planLimit == null || planLimit <= 0) {
            return globalLimit;
        }
        return Math.min(globalLimit, planLimit);
    }

    private ClientException unsupported() {
        return new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
    }

    @Configuration(proxyBeanMethods = false)
    public static class Registrations {
        @Bean
        public OpenAiMediaAdapter compatibleSpeechAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(ModelOperation.SPEECH, UpstreamProtocol.OPENAI_COMPAT, restClient);
        }

        @Bean
        public OpenAiMediaAdapter compatibleTranscriptionAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(ModelOperation.TRANSCRIPTION, UpstreamProtocol.OPENAI_COMPAT, restClient);
        }

        @Bean
        public OpenAiMediaAdapter azureV1SpeechAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(ModelOperation.SPEECH, UpstreamProtocol.AZURE_OPENAI_V1, restClient);
        }

        @Bean
        public OpenAiMediaAdapter azureDeploymentSpeechAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(ModelOperation.SPEECH, UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT, restClient);
        }

        @Bean
        public OpenAiMediaAdapter azureV1TranscriptionAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(ModelOperation.TRANSCRIPTION, UpstreamProtocol.AZURE_OPENAI_V1, restClient);
        }

        @Bean
        public OpenAiMediaAdapter azureDeploymentTranscriptionAdapter(
                @Qualifier(LlmHttpClientConfig.LLM_UPSTREAM_REST_CLIENT) RestClient restClient) {
            return new OpenAiMediaAdapter(
                    ModelOperation.TRANSCRIPTION, UpstreamProtocol.AZURE_OPENAI_DEPLOYMENT, restClient);
        }
    }
}
