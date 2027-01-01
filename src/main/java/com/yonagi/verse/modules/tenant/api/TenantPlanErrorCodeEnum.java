package com.yonagi.verse.modules.tenant.api;

import com.yonagi.verse.common.convention.errorcode.IErrorCode;

/**
 * 租户套餐等级与配额限制专属错误码（占用空闲段 {@code A0018xx}）。
 */
public enum TenantPlanErrorCodeEnum implements IErrorCode {

    /** 个人租户永久免费，禁止升级。 */
    PLAN_PERSONAL_UPGRADE_FORBIDDEN("A001800", "个人租户永久免费，不支持直接升级，请切换或创建团队租户"),

    /** 套餐迁移方向非法（仅允许严格向上升级）。 */
    PLAN_TRANSITION_INVALID("A001801", "目标方案必须高于当前方案等级"),

    /** 套餐版本并发冲突。 */
    PLAN_VERSION_CONFLICT("A001802", "租户方案已发生变化，请刷新后重试"),

    /** 单账号免费版团队租户数量达上限。 */
    PLAN_FREE_TEAM_LIMIT_EXCEEDED("A001803", "每个账号最多拥有 1 个免费版团队租户，请先升级或关闭已有免费团队"),

    /** 成员人数达当前方案上限。 */
    PLAN_MEMBER_LIMIT_EXCEEDED("A001804", "已达到当前方案活跃成员上限，请升级方案"),

    /** 管理员人数达当前方案上限。 */
    PLAN_ADMIN_LIMIT_EXCEEDED("A001805", "已达到当前方案管理员人数上限，请升级方案"),

    /** LLM 服务数量达当前方案上限。 */
    PLAN_LLM_SERVICE_LIMIT_EXCEEDED("A001806", "已达到当前方案 LLM 服务数量上限，请升级方案"),

    /** 活跃 API Key 数量达当前方案上限。 */
    PLAN_API_KEY_LIMIT_EXCEEDED("A001807", "已达到当前方案活跃 API Key 数量上限，请升级方案"),

    /** PlayGround 预设数量达当前方案上限。 */
    PLAN_PLAYGROUND_PRESET_LIMIT_EXCEEDED("A001808", "已达到当前方案 PlayGround 预设数量上限，请升级方案"),

    /** 当前方案不支持该功能。 */
    PLAN_FEATURE_NOT_AVAILABLE("A001809", "当前方案不支持该功能，请升级至标准版或尊享版"),

    /** 自定义限流值超出方案硬顶。 */
    PLAN_RATE_LIMIT_EXCEEDS_CAP("A001810", "自定义限流值超出当前方案上限，请调低或升级方案"),

    /** 多模态媒体载荷大小超出当前方案上限。 */
    PLAN_MULTIMODAL_PAYLOAD_EXCEEDED("A001811", "媒体文件或响应大小超出当前方案上限，请升级方案"),

    /** 用量或审计查询时间跨度/粒度超出当前方案上限。 */
    PLAN_USAGE_WINDOW_EXCEEDED("A001812", "查询时间跨度或粒度超出当前方案限制，请调整范围或升级方案"),

    /** 当前方案不支持该类型报表导出。 */
    PLAN_EXPORT_NOT_ALLOWED("A001813", "当前方案不支持该类型用量报表导出，请升级方案"),

    /** PlayGround 并行对比栏位数超出当前方案上限。 */
    PLAN_PLAYGROUND_LANE_LIMIT_EXCEEDED("A001814", "并行对比栏位数超出当前方案上限，请精简栏位或升级方案"),

    /** 当前环境未开放直连升级。 */
    PLAN_DIRECT_UPGRADE_DISABLED("A001815", "当前环境暂未开放直接升级，请联系管理员或等待付费订阅上线"),

    /** 自定义命名路由组数量达当前方案上限。 */
    PLAN_ROUTE_GROUP_LIMIT_EXCEEDED("A001816", "自定义路由组数量已达当前方案上限，请精简或升级方案");

    private final String code;
    private final String message;

    TenantPlanErrorCodeEnum(String code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
