package com.yonagi.verse.modules.llm.web.dto.routing;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 更新单个 LLM 服务智能路由能力画像覆写请求 DTO。
 */
@Data
public class LlmServiceRouteProfileUpdateReqDTO {

    /** 是否参与智能路由候选池。 */
    @NotNull(message = "是否参与智能路由不能为空")
    private Boolean participateInAuto;

    /** 能力档位覆写（1~4，传空清除覆写回退自动推断）。 */
    @Min(value = 1, message = "能力档位须在 1~4 之间")
    @Max(value = 4, message = "能力档位须在 1~4 之间")
    private Integer capabilityTier;

    /** 通用能力分覆写（0~100，传空回退自动推断）。 */
    @Min(value = 0, message = "通用能力分须在 0~100 之间")
    @Max(value = 100, message = "通用能力分须在 0~100 之间")
    private Integer generalScore;

    /** 推理能力分覆写（0~100，传空回退自动推断）。 */
    @Min(value = 0, message = "推理能力分须在 0~100 之间")
    @Max(value = 100, message = "推理能力分须在 0~100 之间")
    private Integer reasoningScore;

    /** 代码能力分覆写（0~100，传空回退自动推断）。 */
    @Min(value = 0, message = "代码能力分须在 0~100 之间")
    @Max(value = 100, message = "代码能力分须在 0~100 之间")
    private Integer codingScore;

    /** 租户人工优先级偏置（-20~+20）。 */
    @NotNull(message = "优先级偏置不能为空")
    @Min(value = -20, message = "优先级偏置须在 -20~+20 之间")
    @Max(value = 20, message = "优先级偏置须在 -20~+20 之间")
    private Integer priorityBoost;
}
