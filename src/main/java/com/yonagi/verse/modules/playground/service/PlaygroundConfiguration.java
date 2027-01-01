package com.yonagi.verse.modules.playground.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.modules.playground.domain.PlaygroundErrorCodeEnum;
import com.yonagi.verse.modules.tenant.api.TenantPlanErrorCodeEnum;
import com.yonagi.verse.modules.llm.api.UpstreamProtocol;
import com.yonagi.verse.common.util.JsonNumbers;
import com.yonagi.verse.modules.llm.api.LlmModelReadPort;
import com.yonagi.verse.modules.llm.api.PlaygroundModelParameterPolicy;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.CapabilitiesVO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.ConfigDTO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.LaneDTO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.RangeVO;
import com.yonagi.verse.modules.playground.web.dto.WorkbenchTypes.RunConfigDTO;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** 工作台配置规范化及模型级参数范围规则。 */
public final class PlaygroundConfiguration {
    private static final Pattern SERVICE_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Set<String> SUPPORTED_AUTO_ALIASES = Set.of(
            "auto", "auto:balanced", "auto:cost", "auto:quality", "auto:speed");
    private static final Set<String> RESERVED_CUSTOM_SLUGS = Set.of(
            "balanced", "cost", "quality", "speed", "default", "system");
    private static final Pattern CUSTOM_AUTO_SLUG = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,31}$");

    private PlaygroundConfiguration() {
    }

    /** 判断工作台栏位标识是否为受支持的智能路由虚拟别名（含自定义命名路由组 {@code auto:<slug>}）。 */
    public static boolean isAutoAlias(String serviceId) {
        return normalizeAutoAlias(serviceId) != null;
    }

    /** 规范化智能路由虚拟别名（非法、保留词或非路由标识返回 {@code null}）。 */
    public static String normalizeAutoAlias(String serviceId) {
        if (serviceId == null) {
            return null;
        }
        String normalized = serviceId.trim().toLowerCase(Locale.ROOT);
        if (SUPPORTED_AUTO_ALIASES.contains(normalized)) {
            return normalized;
        }
        if (normalized.startsWith("auto:")) {
            String slug = normalized.substring("auto:".length());
            if (CUSTOM_AUTO_SLUG.matcher(slug).matches() && !RESERVED_CUSTOM_SLUGS.contains(slug)) {
                return normalized;
            }
        }
        return null;
    }

    /** 生成独立规范化配置（默认最大 3 栏位）；调用方栏位不会被生成标识或默认值原地改写。 */
    public static ConfigDTO normalize(ConfigDTO input) {
        return normalize(input, 3);
    }

    /** 按租户方案栏位上限生成独立规范化配置。 */
    public static ConfigDTO normalize(ConfigDTO input, int maxLanes) {
        if (input == null || input.getLanes() == null || input.getLanes().isEmpty() || input.getLanes().size() > 3) {
            throw invalid();
        }
        if (input.getLanes().size() > maxLanes) {
            throw new ClientException("当前方案 PlayGround 最多支持 " + maxLanes + " 栏并行对比，请精简栏位或升级方案",
                    TenantPlanErrorCodeEnum.PLAN_PLAYGROUND_LANE_LIMIT_EXCEEDED);
        }
        Set<String> ids = new HashSet<>();
        List<LaneDTO> lanes = new ArrayList<>();
        for (LaneDTO lane : input.getLanes()) {
            if (lane == null) {
                throw invalid();
            }
            String id = normalizedLaneId(lane.getLaneId());
            String rawServiceId = lane.getServiceId();
            String autoAlias = normalizeAutoAlias(rawServiceId);
            String normalizedServiceId;
            if (autoAlias != null) {
                if (!ids.add(id)) {
                    throw invalid();
                }
                normalizedServiceId = autoAlias;
            } else {
                if (!ids.add(id) || rawServiceId == null || !SERVICE_ID.matcher(rawServiceId).matches()) {
                    throw invalid();
                }
                try {
                    Long.parseLong(rawServiceId);
                } catch (NumberFormatException ex) {
                    throw invalid();
                }
                normalizedServiceId = rawServiceId;
            }
            RunConfigDTO run = lane.getConfig();
            if (run != null && run.getSystem() != null && run.getSystem().length() > 100_000) {
                throw invalid();
            }
            RunConfigDTO copy = run == null ? new RunConfigDTO()
                    : new RunConfigDTO(run.getSystem(), run.getTemperature(), run.getTopP(), run.getMaxTokens());
            lanes.add(new LaneDTO(id, normalizedServiceId, copy));
        }
        boolean synced = !Boolean.FALSE.equals(input.getSynced());
        if (synced && lanes.stream().anyMatch(lane -> !lanes.getFirst().getConfig().equals(lane.getConfig()))) {
            throw invalid();
        }
        return new ConfigDTO(lanes, synced, input.getPresetId(), input.getPresetVersion());
    }

    private static String normalizedLaneId(String id) {
        if (id == null) {
            return UUID.randomUUID().toString();
        }
        if (id.length() != 36) {
            throw invalid();
        }
        try {
            return UUID.fromString(id).toString();
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
    }

    /** 提取显式能力；非法历史 Token 上限不发布，工作台上限独立于普通 API。 */
    public static CapabilitiesVO capabilities(LlmModelReadPort.LlmModelView service, UpstreamProtocol protocol) {
        return capabilities(service.providerSettings(), protocol);
    }

    /** 按厂商扩展配置 JSON 提取显式工作台能力。 */
    public static CapabilitiesVO capabilities(String providerSettings, UpstreamProtocol protocol) {
        PlaygroundModelParameterPolicy.ModelCapabilities caps = PlaygroundModelParameterPolicy.capabilities(
                providerSettings, protocol);
        return new CapabilitiesVO(
                caps.system(),
                caps.temperature() == null ? null : new RangeVO(caps.temperature().min(), caps.temperature().max()),
                caps.topP() == null ? null : new RangeVO(caps.topP().min(), caps.topP().max()),
                caps.maxTokens());
    }

    /** 适配内部转发参数，业务判断由同一工作台规则完成。 */
    public static Map<String, Object> parameters(Map<String, ?> config, CapabilitiesVO caps) {
        return PlaygroundModelParameterPolicy.parameters(config, toPolicyCapabilities(caps));
    }

    /** 生成内部上游参数；Token 必须是能力上界内的精确正整数。 */
    public static Map<String, Object> parameters(RunConfigDTO config, CapabilitiesVO caps) {
        return PlaygroundModelParameterPolicy.parameters(
                config.getSystem(), config.getTemperature(), config.getTopP(), config.getMaxTokens(),
                toPolicyCapabilities(caps));
    }

    private static PlaygroundModelParameterPolicy.ModelCapabilities toPolicyCapabilities(CapabilitiesVO caps) {
        return new PlaygroundModelParameterPolicy.ModelCapabilities(
                Boolean.TRUE.equals(caps.getSystem()),
                caps.getTemperature() == null ? null
                        : new PlaygroundModelParameterPolicy.ParameterRange(caps.getTemperature().getMin(), caps.getTemperature().getMax()),
                caps.getTopP() == null ? null
                        : new PlaygroundModelParameterPolicy.ParameterRange(caps.getTopP().getMin(), caps.getTopP().getMax()),
                caps.getMaxTokens());
    }

    /** 统一安全配置错误，不暴露解析细节和用户正文。 */
    public static ClientException invalid() {
        return new ClientException(PlaygroundErrorCodeEnum.INVALID_CONFIG);
    }
}
