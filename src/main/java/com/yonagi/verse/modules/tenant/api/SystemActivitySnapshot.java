package com.yonagi.verse.modules.tenant.api;

import java.time.LocalDateTime;

/**
 * 预算/告警等上游模块写入系统租户动态的纯值快照，避免租户域反向依赖预算实体。
 */
public record SystemActivitySnapshot(
        /** 触发时刻固化的动态记录开关状态。 */ Boolean activityEnabledSnapshot,
        /** 幂等动态事件 ID。 */ String activityEventId,
        /** 租户 ID。 */ Long tenantId,
        /** 作用域类型（TENANT / LLM）。 */ String scopeType,
        /** 作用域名称（租户名称）。 */ String scopeName,
        /** 模型服务 ID（LLM 作用域时使用）。 */ Long serviceId,
        /** 模型服务名称（LLM 作用域时使用）。 */ String serviceName,
        /** 周期类型（DAY / WEEK / MONTH）。 */ String periodType,
        /** 周期开始时间（北京时间）。 */ LocalDateTime periodStart,
        /** 周期结束时间（北京时间）。 */ LocalDateTime periodEnd,
        /** 触发时间（北京时间）。 */ LocalDateTime triggeredAt,
        /** 可重试时间（北京时间，可为空）。 */ LocalDateTime retryAt) {
}
