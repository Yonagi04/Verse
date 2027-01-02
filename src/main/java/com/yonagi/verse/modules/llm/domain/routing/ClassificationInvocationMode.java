package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 复杂度分类器调用上下文，用于区分生产热路径、Dry-Run 模拟与租户旁路影子评估。
 */
public enum ClassificationInvocationMode {
    /** 生产 API Key 转发或 PlayGround 工作台实时路由热路径。 */
    LIVE,
    /** 控制面只读 Dry-Run 模拟（支持同步双跑观测并受独立并发信号量约束）。 */
    DRY_RUN,
    /** 固定模型成功后的租户影子模式旁路评估（默认不抢占线上 ONNX 池，绝不嵌套触发分类器影子池）。 */
    TENANT_SHADOW,
    /** Responses {@code previous_response_id} 强绑定直达路径：仅做启发式分类，直接短路跳过 ONNX 池。 */
    PINNED_FAST_PATH
}
