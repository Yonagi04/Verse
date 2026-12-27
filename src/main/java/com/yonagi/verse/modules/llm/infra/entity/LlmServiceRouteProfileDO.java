package com.yonagi.verse.modules.llm.infra.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * LLM 模型智能路由能力画像覆写实体（按 serviceId 1:1 懒创建）。
 */
@Data
@TableName("t_llm_service_route_profile")
public class LlmServiceRouteProfileDO {

    /** 自增主键。 */
    private Long id;

    /** 归属租户业务 ID。 */
    private Long tenantId;

    /** 关联 LLM 服务业务 ID。 */
    private Long serviceId;

    /** 是否参与智能路由候选池：0=不参与，1=参与。 */
    private Integer participateInAuto;

    /** 能力档位覆写（1~4），为空按自动推断。 */
    private Integer capabilityTier;

    /** 通用能力分覆写（0~100），为空按自动推断。 */
    private Integer generalScore;

    /** 推理能力分覆写（0~100），为空按自动推断。 */
    private Integer reasoningScore;

    /** 代码能力分覆写（0~100），为空按自动推断。 */
    private Integer codingScore;

    /** 租户人工优先级偏置（-20~+20）。 */
    private Integer priorityBoost;

    /** 最近修改人用户 ID。 */
    private Long updatedBy;

    /** 创建时间。 */
    private LocalDateTime createTime;

    /** 更新时间。 */
    private LocalDateTime updateTime;
}
