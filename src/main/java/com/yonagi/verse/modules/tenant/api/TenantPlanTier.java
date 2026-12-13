package com.yonagi.verse.modules.tenant.api;

import java.util.Locale;

/**
 * 租户套餐等级枚举。
 *
 * <p>按能力阶梯单调递增：{@link #FREE} &lt; {@link #STANDARD} &lt; {@link #PREMIUM}。
 * 个人租户（{@code PERSONAL}）由策略层强制约束为 {@link #FREE}。</p>
 */
public enum TenantPlanTier {

    /** 免费版：个人与 3 人内早期试用团队。 */
    FREE(0, "免费版"),

    /** 标准版：成长型 AI 研发团队。 */
    STANDARD(1, "标准版"),

    /** 尊享版：中大型企业与高并发核心业务线。 */
    PREMIUM(2, "尊享版");

    private final int level;
    private final String displayName;

    TenantPlanTier(int level, String displayName) {
        this.level = level;
        this.displayName = displayName;
    }

    /** 等级序号，数值越大能力越高。 */
    public int level() {
        return level;
    }

    /** 中文展示名称。 */
    public String displayName() {
        return displayName;
    }

    /** 判断当前等级是否达到或高于目标等级。 */
    public boolean isAtLeast(TenantPlanTier required) {
        return required != null && this.level >= required.level;
    }

    /** 判断当前等级是否严格高于给定等级。 */
    public boolean isHigherThan(TenantPlanTier other) {
        return other != null && this.level > other.level;
    }

    /** 严格解析套餐编码，非法或空白返回 {@code null}。 */
    public static TenantPlanTier fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        for (TenantPlanTier tier : values()) {
            if (tier.name().equals(normalized)) {
                return tier;
            }
        }
        return null;
    }

    /** 解析套餐编码，缺失或非法时安全回退至 {@link #FREE}。 */
    public static TenantPlanTier fromCodeOrDefault(String code) {
        TenantPlanTier parsed = fromCode(code);
        return parsed == null ? FREE : parsed;
    }
}
