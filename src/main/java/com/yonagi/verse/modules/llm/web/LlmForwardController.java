package com.yonagi.verse.modules.llm.web;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.yonagi.verse.common.convention.exception.AbstractException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.llm.api.ForwardResult;
import com.yonagi.verse.modules.llm.api.LlmForwardErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.ModelOperation;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.llm.api.RouteRateLimitException;
import com.yonagi.verse.modules.llm.api.RouteRequestOptions;
import com.yonagi.verse.modules.llm.api.RouteResponseHeaders;
import com.yonagi.verse.modules.llm.api.StreamForwardResult;
import com.yonagi.verse.modules.llm.domain.routing.RouteAliasResolver;
import com.yonagi.verse.modules.llm.infra.provider.AdapterExchange;
import com.yonagi.verse.common.security.UserContext;
import com.yonagi.verse.common.security.UserContextHolder;
import com.yonagi.verse.common.util.SnowflakeIdUtil;
import com.yonagi.verse.modules.llm.api.OpenAiCostErrorResponseFactory;
import com.yonagi.verse.modules.llm.api.OpenAiErrorRespDTO;
import com.yonagi.verse.modules.llm.web.dto.OpenAiModelListRespDTO;
import com.yonagi.verse.modules.llm.api.LlmForwardService;
import com.yonagi.verse.modules.llm.service.InFlightRequestCoalescer;
import com.yonagi.verse.modules.tenant.api.TenantAccessPort;
import com.yonagi.verse.modules.tenant.api.TenantPlanEntitlement;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.codec.ServerSentEvent;
import org.reactivestreams.Publisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * LLM 转发控制器 — OpenAI 兼容端点，不走 Result 包装，直接透传 OpenAI 响应。
 * 网关业务异常在此转为 OpenAI error 格式，避免落入 GlobalExceptionHandler 的 Result 包装。
 *
 * @author Yonagi
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/openai")
public class LlmForwardController {

    private static final String HEADER_REQUEST_ID = "x-request-id";
    private static final String HEADER_ROUTE_STRATEGY_REQ = "X-Verse-Route-Strategy";
    private static final String HEADER_ROUTE_SESSION_REQ = "X-Verse-Session-Id";
    private static final String MODEL_LIST_OBJECT = "list";
    private static final String MODEL_OBJECT = "model";

    /**
     * 限流 429 的 Retry-After 秒数（RPM/TPM 均以 1 分钟为窗口）
     */
    private static final long RETRY_AFTER_SECONDS = 60L;

    private final LlmForwardService llmForwardService;
    private final InFlightRequestCoalescer inFlightRequestCoalescer;
    private final TenantAccessPort tenantAccess;

    @Autowired
    public LlmForwardController(LlmForwardService llmForwardService,
                                InFlightRequestCoalescer inFlightRequestCoalescer,
                                TenantAccessPort tenantAccess) {
        this(llmForwardService, inFlightRequestCoalescer,
                Objects.requireNonNull(tenantAccess, "tenantAccess"), true);
    }

    /** 兼容既有两参单测构造器（生产环境由 Spring 调用 @Autowired 全参构造器强制注入）。 */
    public LlmForwardController(LlmForwardService llmForwardService,
                                InFlightRequestCoalescer inFlightRequestCoalescer) {
        this(llmForwardService, inFlightRequestCoalescer, null, false);
    }

    private LlmForwardController(LlmForwardService llmForwardService,
                                 InFlightRequestCoalescer inFlightRequestCoalescer,
                                 TenantAccessPort tenantAccess,
                                 boolean ignored) {
        this.llmForwardService = llmForwardService;
        this.inFlightRequestCoalescer = inFlightRequestCoalescer;
        this.tenantAccess = tenantAccess;
    }

    @Value("${verse.llm.media.max-upload-bytes:26214400}")
    private long maxUploadBytes = 25L * 1024 * 1024;

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Publisher<String>> oversizedMultipart(MaxUploadSizeExceededException ignored) {
        String requestId = String.valueOf(SnowflakeIdUtil.nextId());
        return toOpenAiError(new ClientException(LlmForwardErrorCodeEnum.REQUEST_TOO_LARGE), requestId);
    }

    @PostMapping(value = "/audio/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> transcribe(@RequestParam("model") String model,
                                         @RequestPart("file") MultipartFile file,
                                         @RequestParam(value = "response_format", required = false) String format,
                                         @RequestParam(value = "language", required = false) String language,
                                         @RequestParam(value = "prompt", required = false) String prompt,
                                         @RequestParam(value = "temperature", required = false) String temperature) {
        String requestId = String.valueOf(SnowflakeIdUtil.nextId());
        try {
            UserContext ctx = UserContextHolder.get();
            if (tenantAccess != null && ctx != null && ctx.getCurrentTenantId() != null) {
                TenantPlanEntitlement entitlement = tenantAccess.requireActiveTenant(ctx.getCurrentTenantId()).entitlement();
                if (!entitlement.multimodalEnabled()) {
                    throw new ClientException("当前方案不支持语音转写多模态能力，请升级至标准版或尊享版",
                            TenantPlanErrorCodeEnum.PLAN_FEATURE_NOT_AVAILABLE);
                }
                if (entitlement.maxMediaBytes() > 0 && file.getSize() > entitlement.maxMediaBytes()) {
                    throw new ClientException("音频上传大小超出当前方案上限（" + (entitlement.maxMediaBytes() / (1024 * 1024)) + " MB），请升级方案",
                            TenantPlanErrorCodeEnum.PLAN_MULTIMODAL_PAYLOAD_EXCEEDED);
                }
            }
            if (file.getSize() > maxUploadBytes) {
                throw new ClientException(LlmForwardErrorCodeEnum.REQUEST_TOO_LARGE);
            }
            if (file.getContentType() == null) {
                throw new ClientException(LlmForwardErrorCodeEnum.CAPABILITY_UNSUPPORTED);
            }
            Map<String, String> fields = new LinkedHashMap<>();
            if (format != null) {
                fields.put("response_format", format);
            }
            if (language != null) {
                fields.put("language", language);
            }
            if (prompt != null) {
                fields.put("prompt", prompt);
            }
            if (temperature != null) {
                fields.put("temperature", temperature);
            }
            AdapterExchange.MultipartRequest request = new AdapterExchange.MultipartRequest(
                    ModelOperation.TRANSCRIPTION, fields, file.getOriginalFilename(),
                    MediaType.parseMediaType(file.getContentType()), file.getBytes());
            AdapterExchange.Result result = llmForwardService.media(UserContextHolder.get(),
                    ModelOperation.TRANSCRIPTION, model, request, requestId, Instant.now());
            AdapterExchange.BinaryResult binary = (AdapterExchange.BinaryResult) result;
            return ResponseEntity.ok().contentType(binary.contentType())
                    .header(HEADER_REQUEST_ID, requestId).body(binary.body());
        } catch (AbstractException e) {
            return toOpenAiMediaError(e, requestId);
        } catch (Exception e) {
            log.error("[llm-forward] 转写失败: requestId={}", requestId, e);
            return toOpenAiMediaError(new ServerException(LlmForwardErrorCodeEnum.FORWARD_FAILED), requestId);
        }
    }

    @PostMapping(value = "/audio/speech", produces = {"audio/mpeg", "audio/opus", "audio/aac", "audio/flac", "audio/wav", "audio/pcm", MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<?> speech(@RequestBody String body) {
        String requestId = String.valueOf(SnowflakeIdUtil.nextId());
        try {
            JSONObject json = JSON.parseObject(body);
            if (json == null || json.getString("model") == null) {
                throw new ClientException(LlmForwardErrorCodeEnum.MODEL_NOT_FOUND);
            }
            AdapterExchange.Result result = llmForwardService.media(UserContextHolder.get(), ModelOperation.SPEECH,
                    json.getString("model"), new AdapterExchange.JsonRequest(ModelOperation.SPEECH, json),
                    requestId, Instant.now());
            AdapterExchange.BinaryResult binary = (AdapterExchange.BinaryResult) result;
            return ResponseEntity.ok().contentType(binary.contentType())
                    .header(HEADER_REQUEST_ID, requestId).body(binary.body());
        } catch (AbstractException e) {
            return toOpenAiMediaError(e, requestId);
        } catch (Exception e) {
            log.error("[llm-forward] 语音生成失败: requestId={}", requestId, e);
            return toOpenAiMediaError(new ServerException(LlmForwardErrorCodeEnum.FORWARD_FAILED), requestId);
        }
    }

    /** 兼容既有单测直接 Java 调用的无头重载。 */
    public ResponseEntity<Publisher<String>> responses(String body) {
        return responses(body, null, null);
    }

    @PostMapping(value = "/responses", produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public ResponseEntity<Publisher<String>> responses(
            @RequestBody String body,
            @RequestHeader(value = HEADER_ROUTE_STRATEGY_REQ, required = false) String routeStrategy,
            @RequestHeader(value = HEADER_ROUTE_SESSION_REQ, required = false) String routeSessionId) {
        return jsonOperation(ModelOperation.RESPONSES, body, RouteRequestOptions.of(routeStrategy, routeSessionId));
    }

    @PostMapping(value = "/embeddings", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Publisher<String>> embeddings(@RequestBody String body) {
        return jsonOperation(ModelOperation.EMBEDDINGS, body, RouteRequestOptions.EMPTY);
    }

    @PostMapping(value = "/images/generations", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Publisher<String>> images(@RequestBody String body) {
        return jsonOperation(ModelOperation.IMAGE_GENERATION, body, RouteRequestOptions.EMPTY);
    }

    private ResponseEntity<Publisher<String>> jsonOperation(ModelOperation operation,
                                                            String body,
                                                            RouteRequestOptions routeOptions) {
        UserContext ctx = UserContextHolder.get();
        String requestId = String.valueOf(SnowflakeIdUtil.nextId());
        Instant started = Instant.now();
        try {
            if (operation == ModelOperation.RESPONSES && isStreamRequest(body)) {
                StreamForwardResult streamResult = invokeResponsesStream(ctx, body, routeOptions, requestId, started);
                Flux<String> events = streamResult.stream().map(this::toNamedSse);
                ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                        .contentType(MediaType.TEXT_EVENT_STREAM)
                        .header(HEADER_REQUEST_ID, requestId);
                applyRouteHeaders(builder, streamResult.routeHeaders());
                return builder.body(events);
            }
            invokePreflight(ctx, operation, body, routeOptions);
            ForwardResult forwardResult;
            String responseId = requestId;
            if (operation == ModelOperation.IMAGE_GENERATION) {
                forwardResult = invokeJsonCompletion(ctx, operation, body, routeOptions, requestId, started);
            } else {
                InFlightRequestCoalescer.CoalescedResult<ForwardResult> coalesced =
                        inFlightRequestCoalescer.executeTyped(
                                ctx, operation, MediaType.APPLICATION_JSON_VALUE,
                                routeHeaderFingerprint(routeOptions), body, requestId,
                                () -> invokeJsonCompletion(ctx, operation, body, routeOptions, requestId, started));
                forwardResult = coalesced.payload();
                responseId = coalesced.requestId();
            }
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HEADER_REQUEST_ID, responseId);
            applyRouteHeaders(builder, forwardResult.routeHeaders());
            return builder.body(Mono.just(forwardResult.body()));
        } catch (AbstractException e) {
            return toOpenAiError(e, requestId);
        } catch (Exception e) {
            log.error("[llm-forward] JSON 能力转发失败: requestId={}", requestId, e);
            return toOpenAiError(new ServerException(LlmForwardErrorCodeEnum.FORWARD_FAILED), requestId);
        }
    }

    private String toNamedSse(ServerSentEvent<String> sse) {
        StringBuilder frame = new StringBuilder();
        if (sse.id() != null) {
            frame.append("id: ").append(sse.id()).append('\n');
        }
        if (sse.event() != null) {
            frame.append("event: ").append(sse.event()).append('\n');
        }
        if (sse.data() != null) {
            String normalized = sse.data().replace("\r\n", "\n").replace('\r', '\n');
            frame.append("data: ").append(normalized.replace("\n", "\ndata: ")).append('\n');
        }
        return frame.append('\n').toString();
    }

    /** 兼容既有单测直接 Java 调用的无头重载。 */
    public ResponseEntity<Publisher<String>> chatCompletion(String body) {
        return chatCompletion(body, null, null);
    }

    @PostMapping(
            value = "/chat/completions",
            produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public ResponseEntity<Publisher<String>> chatCompletion(
            @RequestBody String body,
            @RequestHeader(value = HEADER_ROUTE_STRATEGY_REQ, required = false) String routeStrategy,
            @RequestHeader(value = HEADER_ROUTE_SESSION_REQ, required = false) String routeSessionId) {
        UserContext ctx = UserContextHolder.get();
        String requestId = String.valueOf(SnowflakeIdUtil.nextId());
        Instant requestStartedAt = Instant.now();
        RouteRequestOptions routeOptions = RouteRequestOptions.of(routeStrategy, routeSessionId);
        if (isStreamRequest(body)) {
            return streamCompletion(ctx, body, routeOptions, requestId, requestStartedAt);
        }
        try {
            invokePreflight(ctx, ModelOperation.CHAT_COMPLETIONS, body, routeOptions);
            InFlightRequestCoalescer.CoalescedResult<ForwardResult> coalesced =
                    inFlightRequestCoalescer.executeTyped(
                            ctx,
                            ModelOperation.CHAT_COMPLETIONS,
                            MediaType.APPLICATION_JSON_VALUE,
                            routeHeaderFingerprint(routeOptions),
                            body,
                            requestId,
                            () -> invokeChatCompletion(ctx, body, routeOptions, requestId, requestStartedAt)
                    );
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HEADER_REQUEST_ID, coalesced.requestId());
            applyRouteHeaders(builder, coalesced.payload().routeHeaders());
            return builder.body(Mono.just(coalesced.payload().body()));
        } catch (AbstractException e) {
            return toOpenAiError(e, requestId);
        } catch (Exception e) {
            log.error("[llm-forward] 未预期异常: requestId={}", requestId, e);
            return toOpenAiError(new ServerException(LlmForwardErrorCodeEnum.FORWARD_FAILED), requestId);
        }
    }

    /**
     * 流式转发：pre-flight 失败同步转 OpenAI JSON error；成功后返回精确路由响应头与 SSE 事件流。
     */
    private ResponseEntity<Publisher<String>> streamCompletion(UserContext ctx, String body,
                                                               RouteRequestOptions routeOptions,
                                                               String requestId, Instant requestStartedAt) {
        try {
            StreamForwardResult streamResult = invokeChatStream(ctx, body, routeOptions, requestId, requestStartedAt);
            Flux<String> flux = streamResult.stream().map(this::toDataOnlySse);
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .header(HEADER_REQUEST_ID, requestId);
            applyRouteHeaders(builder, streamResult.routeHeaders());
            return builder.body(flux);
        } catch (AbstractException e) {
            return toOpenAiError(e, requestId);
        } catch (Exception e) {
            log.error("[llm-forward] 流式转发未预期异常: requestId={}", requestId, e);
            return toOpenAiError(new ServerException(LlmForwardErrorCodeEnum.FORWARD_FAILED), requestId);
        }
    }

    private void invokePreflight(UserContext ctx, ModelOperation operation, String body,
                                 RouteRequestOptions routeOptions) {
        if (!requiresRoutingMetadata(body, routeOptions)) {
            llmForwardService.preflight(ctx, operation, body);
        } else {
            llmForwardService.preflight(ctx, operation, body, routeOptions);
        }
    }

    private ForwardResult invokeJsonCompletion(UserContext ctx, ModelOperation operation, String body,
                                               RouteRequestOptions routeOptions, String requestId, Instant started) {
        if ((operation != ModelOperation.RESPONSES && operation != ModelOperation.CHAT_COMPLETIONS)
                || !requiresRoutingMetadata(body, routeOptions)) {
            return new ForwardResult(llmForwardService.jsonCompletion(ctx, operation, body, requestId, started), null);
        }
        return llmForwardService.jsonCompletionWithHeaders(ctx, operation, body, routeOptions, requestId, started);
    }

    private ForwardResult invokeChatCompletion(UserContext ctx, String body, RouteRequestOptions routeOptions,
                                               String requestId, Instant started) {
        if (!requiresRoutingMetadata(body, routeOptions)) {
            return new ForwardResult(llmForwardService.chatCompletion(ctx, body, requestId, started), null);
        }
        return llmForwardService.chatCompletionWithHeaders(ctx, body, routeOptions, requestId, started);
    }

    private StreamForwardResult invokeResponsesStream(UserContext ctx, String body, RouteRequestOptions routeOptions,
                                                      String requestId, Instant started) {
        if (!requiresRoutingMetadata(body, routeOptions)) {
            return new StreamForwardResult(llmForwardService.responsesStream(ctx, body, requestId, started), null);
        }
        return llmForwardService.responsesStreamWithHeaders(ctx, body, routeOptions, requestId, started);
    }

    private StreamForwardResult invokeChatStream(UserContext ctx, String body, RouteRequestOptions routeOptions,
                                                 String requestId, Instant started) {
        if (!requiresRoutingMetadata(body, routeOptions)) {
            return new StreamForwardResult(llmForwardService.chatCompletionStream(ctx, body, requestId, started), null);
        }
        return llmForwardService.chatCompletionStreamWithHeaders(ctx, body, routeOptions, requestId, started);
    }

    private boolean requiresRoutingMetadata(String body, RouteRequestOptions routeOptions) {
        if (routeOptions != null && (routeOptions.strategyHeader() != null || routeOptions.sessionId() != null)) {
            return true;
        }
        try {
            JSONObject json = JSON.parseObject(body);
            return json != null && RouteAliasResolver.isReservedAlias(json.getString("model"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private void applyRouteHeaders(ResponseEntity.BodyBuilder builder, RouteResponseHeaders headers) {
        if (headers == null) {
            return;
        }
        builder.header(RouteResponseHeaders.HEADER_ROUTED_MODEL, headers.routedModel())
                .header(RouteResponseHeaders.HEADER_ROUTE_STRATEGY, headers.strategy())
                .header(RouteResponseHeaders.HEADER_ROUTE_COMPLEXITY, headers.complexity())
                .header(RouteResponseHeaders.HEADER_ROUTE_LATENCY_MS, String.valueOf(headers.routeLatencyMs()))
                .header(RouteResponseHeaders.HEADER_ROUTE_ATTEMPTS, String.valueOf(headers.attempts()));
        if (headers.requestedModel() != null && !headers.requestedModel().isBlank()) {
            builder.header(RouteResponseHeaders.HEADER_ROUTE_ALIAS, headers.requestedModel());
        }
    }

    private String routeHeaderFingerprint(RouteRequestOptions options) {
        if (options == null || (options.strategyHeader() == null && options.sessionId() == null)) {
            return "";
        }
        String strategy = options.strategyHeader() == null ? "" : options.strategyHeader().toUpperCase(java.util.Locale.ROOT);
        String session = options.sessionId() == null ? "" : options.sessionId();
        return strategy + "|" + session;
    }

    /**
     * Spring MVC 以文本流逐块写出已经编码好的 data-only SSE 帧。
     * OpenAI Chat Completions 流只依赖 data 字段，末尾的 [DONE] 也按同样格式透传。
     */
    private String toDataOnlySse(ServerSentEvent<String> sse) {
        String data = sse.data();
        if (data == null) {
            return ":\n\n";
        }
        String normalized = data.replace("\r\n", "\n").replace('\r', '\n');
        return "data: " + normalized.replace("\n", "\ndata: ") + "\n\n";
    }

    /**
     * 解析请求体判断是否流式（stream=true）。
     */
    private boolean isStreamRequest(String body) {
        try {
            JSONObject json = JSON.parseObject(body);
            return json != null && Boolean.TRUE.equals(json.getBoolean("stream"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 返回当前租户的 OpenAI 兼容模型列表。 */
    @GetMapping("/models")
    public ResponseEntity<String> listModels() {
        UserContext ctx = UserContextHolder.get();
        Long tenantId = ctx == null ? null : ctx.getCurrentTenantId();
        List<String> models = llmForwardService.listModels(tenantId);

        List<OpenAiModelListRespDTO.ModelDTO> data = models.stream()
                .map(name -> new OpenAiModelListRespDTO.ModelDTO(name, MODEL_OBJECT))
                .toList();
        OpenAiModelListRespDTO body = new OpenAiModelListRespDTO(MODEL_LIST_OBJECT, data);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.toJSONString(body));
    }

    /**
     * 业务异常 → OpenAI error 格式。
     */
    private ResponseEntity<Publisher<String>> toOpenAiError(AbstractException e, String requestId) {
        if (OpenAiCostErrorResponseFactory.supports(e)) {
            return OpenAiCostErrorResponseFactory.headers(e, requestId, Instant.now())
                    .body(Mono.just(OpenAiCostErrorResponseFactory.body(e, requestId)));
        }
        if (e instanceof RouteRateLimitException rateLimit) {
            return routeRateLimitHeaders(rateLimit, requestId).body(Mono.just(routeRateLimitErrorJson(rateLimit)));
        }
        String code = e.getErrorCode();
        HttpStatus status = statusFor(code);
        ResponseEntity.BodyBuilder builder = errorHeaders(status, requestId);
        return builder.body(Mono.just(openAiErrorJson(e)));
    }

    /** 二进制接口的错误体必须是实际 JSON 字符串，不能把 Mono 交给 Jackson 序列化。 */
    private ResponseEntity<String> toOpenAiMediaError(AbstractException e, String requestId) {
        if (OpenAiCostErrorResponseFactory.supports(e)) {
            return OpenAiCostErrorResponseFactory.headers(e, requestId, Instant.now())
                    .body(OpenAiCostErrorResponseFactory.body(e, requestId));
        }
        if (e instanceof RouteRateLimitException rateLimit) {
            return routeRateLimitHeaders(rateLimit, requestId).body(routeRateLimitErrorJson(rateLimit));
        }
        return errorHeaders(statusFor(e.getErrorCode()), requestId).body(openAiErrorJson(e));
    }

    private ResponseEntity.BodyBuilder routeRateLimitHeaders(RouteRateLimitException rateLimit, String requestId) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HEADER_REQUEST_ID, requestId)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(rateLimit.getRetryAfterSeconds()));
    }

    private String routeRateLimitErrorJson(RouteRateLimitException rateLimit) {
        return JSON.toJSONString(OpenAiErrorRespDTO.rateLimitError(
                rateLimit.getErrorMessage(), rateLimit.getErrorCode()));
    }

    private ResponseEntity.BodyBuilder errorHeaders(HttpStatus status, String requestId) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HEADER_REQUEST_ID, requestId);
        if (status == HttpStatus.TOO_MANY_REQUESTS) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(RETRY_AFTER_SECONDS));
        }
        return builder;
    }

    private String openAiErrorJson(AbstractException e) {
        return JSON.toJSONString(OpenAiErrorRespDTO.gatewayError(e.getErrorMessage(), e.getErrorCode()));
    }

    private HttpStatus statusFor(String code) {
        if (code == null) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
        return switch (code) {
            case "A000800", "A000804", "A000812" -> HttpStatus.NOT_FOUND;
            case "A000801" -> HttpStatus.UNAUTHORIZED;
            case "A000802", "A000814" -> HttpStatus.TOO_MANY_REQUESTS;
            case "A000815", "A000816" -> HttpStatus.BAD_REQUEST;
            case "A000803" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "B000801", "B000802" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "A000805" -> HttpStatus.GATEWAY_TIMEOUT;
            case "A001809" -> HttpStatus.FORBIDDEN;
            case "A000806", "A001811" -> HttpStatus.PAYLOAD_TOO_LARGE;
            case "C000800" -> HttpStatus.BAD_GATEWAY;
            default -> HttpStatus.BAD_REQUEST;
        };
    }
}
