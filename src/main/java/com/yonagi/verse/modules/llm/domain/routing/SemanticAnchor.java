package com.yonagi.verse.modules.llm.domain.routing;

/**
 * 预编码的不可变语义原型锚点。
 *
 * @param id               锚点唯一标识（如 {@code l4-reasoning-proof-01}）
 * @param category         面向前端展示的简短中文类目名（如“数学证明与公式推导”）
 * @param tier             锚点归属的复杂度档位
 * @param domain           锚点归属的任务主领域
 * @param weight           投票权重（必须为有限正数，默认 1.0）
 * @param normalizedVector 启动期一次性预编码的 L2 归一化只读向量（调用方严禁修改）
 */
public record SemanticAnchor(
        /** 锚点唯一标识。 */
        String id,
        /** 面向前端展示的简短中文类目名。 */
        String category,
        /** 复杂度档位。 */
        ComplexityTier tier,
        /** 任务主领域。 */
        TaskDomain domain,
        /** 投票权重（> 0）。 */
        double weight,
        /** L2 归一化只读向量。 */
        float[] normalizedVector) {
}
