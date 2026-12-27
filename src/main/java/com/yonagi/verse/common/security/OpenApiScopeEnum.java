package com.yonagi.verse.common.security;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OpenAPI 开放平台标准权限 Scope 枚举（闭集权威定义）。
 *
 * <p>位于 {@code common.security}，零业务模块依赖；全部 14 个 Scope 序列化为 JSON 数组约 206 字节，
 * 远小于 {@code t_openapi_key.scopes_json VARCHAR(512)} 上界。</p>
 */
public enum OpenApiScopeEnum {

    /** 身份与当前密钥自检只读权限。 */
    IDENTITY_READ("identity:read", "identity", "身份与密钥自检",
            "读取当前账号脱敏基础资料与本密钥权限元数据", false),

    /** 租户与成员信息只读权限。 */
    TENANT_READ("tenant:read", "tenant", "租户与成员只读",
            "查询租户列表、详情、概览、成员、邀请码、加入申请、设置、套餐与动态", false),

    /** 租户与成员管理写权限（不含发送公告）。 */
    TENANT_WRITE("tenant:write", "tenant", "租户与成员管理",
            "创建租户、更新资料与设置、管理成员角色、邀请码及审批加入申请", true),

    /** 推理 API Key 只读权限。 */
    APIKEY_READ("apikey:read", "apikey", "LLM API Key 只读",
            "查询本人名下推理 API Key 列表与单 Key 成本水位", false),

    /** 推理 API Key 生命周期写权限。 */
    APIKEY_WRITE("apikey:write", "apikey", "LLM API Key 管理",
            "创建、更新与吊销本人名下推理 API Key", true),

    /** 用量报表与个人活动日历只读权限。 */
    USAGE_READ("usage:read", "usage", "用量与活动统计只读",
            "查询租户用量报表、排行与筛选项及本人模型调用活动日历", false),

    /** 模型服务配置只读权限。 */
    LLM_READ("llm:read", "llm", "模型服务只读",
            "查询全局模型标签、租户模型服务列表与脱敏详情", false),

    /** 模型服务配置写权限。 */
    LLM_WRITE("llm:write", "llm", "模型服务管理",
            "注册、更新、启用与停用租户模型服务", true),

    /** 调用审计日志只读权限（高敏，独立于模型只读）。 */
    AUDIT_READ("audit:read", "audit", "调用审计只读（高敏）",
            "查询模型调用审计列表与详情（含完整 Prompt 与 Response）", false),

    /** 成本预算与费用预警只读权限。 */
    BUDGET_READ("budget:read", "budget", "成本预算与预警只读",
            "查询租户/模型成本水位、告警渠道就绪度与个人费用预警配置", false),

    /** 成本预算与费用预警写权限。 */
    BUDGET_WRITE("budget:write", "budget", "成本预算与预警配置",
            "配置租户/模型成本限额与预警策略及个人费用预警", true),

    /** 站内通知只读权限。 */
    NOTIFICATION_READ("notification:read", "notification", "站内通知只读",
            "查询本人通知收件箱、未读数、通知详情与租户近期公告", false),

    /** 通知发送与已读标记写权限。 */
    NOTIFICATION_WRITE("notification:write", "notification", "通知发送与已读",
            "发送租户公告及标记本人通知为已读", true),

    /** 财务账单与自动续费订阅只读权限。 */
    BILLING_READ("billing:read", "billing", "账单与订阅只读",
            "查询支付定价目录、团队历史支付订单与当前自动续费订阅状态", false);

    private static final Map<String, OpenApiScopeEnum> BY_CODE;

    static {
        Map<String, OpenApiScopeEnum> map = new LinkedHashMap<>();
        for (OpenApiScopeEnum scope : values()) {
            map.put(scope.code, scope);
        }
        BY_CODE = Collections.unmodifiableMap(map);
    }

    private final String code;
    private final String group;
    private final String label;
    private final String description;
    private final boolean write;

    OpenApiScopeEnum(String code, String group, String label, String description, boolean write) {
        this.code = code;
        this.group = group;
        this.label = label;
        this.description = description;
        this.write = write;
    }

    /** 返回标准 Scope 编码（如 {@code tenant:read}）。 */
    public String code() {
        return code;
    }

    /** 返回所属领域分组标识。 */
    public String group() {
        return group;
    }

    /** 返回面向用户的中文短标题。 */
    public String label() {
        return label;
    }

    /** 返回面向用户的中文权限范围说明。 */
    public String description() {
        return description;
    }

    /** 是否属于写操作 Scope。 */
    public boolean isWrite() {
        return write;
    }

    /**
     * 按标准编码查找 Scope 枚举；未命中或入参为 {@code null} 时返回 {@code null}。
     *
     * @param code Scope 编码
     * @return 对应枚举，未找到返回 {@code null}
     */
    public static OpenApiScopeEnum fromCode(String code) {
        if (code == null) {
            return null;
        }
        return BY_CODE.get(code);
    }
}
