package com.yonagi.verse.common.convention.errorcode;

/**
 * 平台通用与跨层底座错误码定义。
 */
public enum BaseErrorCode implements IErrorCode {

    // ========== 一级宏观错误码 客户端错误 ==========
    CLIENT_ERROR("A000001", "用户端错误"),
    UPLOAD_FILE_SIZE_EXCEED("A000002", "上传文件大小超过上限，最大允许5MB"),

    // ========== 二级宏观错误码 用户注册错误 ==========
    USER_REGISTER_ERROR("A000100", "用户注册错误"),
    USER_NAME_VERIFY_ERROR("A000110", "用户名校验失败"),
    USER_NAME_EXIST_ERROR("A000111", "用户名已存在"),
    USER_NAME_SENSITIVE_ERROR("A000112", "用户名包含敏感词"),
    USER_NAME_SPECIAL_CHARACTER_ERROR("A000113", "用户名包含特殊字符"),
    PASSWORD_VERIFY_ERROR("A000120", "密码校验失败"),
    PASSWORD_SHORT_ERROR("A000121", "密码长度不够"),
    PHONE_VERIFY_ERROR("A000151", "手机格式校验失败"),

    // ========== 二级宏观错误码 系统请求缺少幂等Token ==========
    IDEMPOTENT_TOKEN_NULL_ERROR("A000200", "幂等Token为空"),
    IDEMPOTENT_TOKEN_DELETE_ERROR("A000201", "幂等Token已被使用或失效"),

    // ========== 二级宏观错误码 Token 与安全认证 ==========
    TOKEN_INVALID("A000210", "Token 无效"),
    TOKEN_EXPIRED("A000212", "Token 已过期"),
    TOKEN_MISSING("A000213", "缺少认证 Token"),
    API_KEY_INVALID("A000801", "API Key 无效或已吊销"),
    COST_LIMIT_EXCEEDED("A000809", "此 API Key 的调用成本已达到限额"),
    SESSION_CHANGED("A002107", "发起绑定的登录会话已变化，请重新发起"),
    SECURITY_FLOW_IN_PROGRESS("A002110", "认证正在处理，请稍后查询"),

    // ========== 二级宏观错误码 用户登录 ==========
    USER_LOGIN_ERROR("A000130", "用户登录失败"),
    USER_NOT_EXIST_ERROR("A000131", "用户不存在"),
    USER_PASSWORD_ERROR("A000132", "用户名或密码错误"),
    USER_STATUS_DISABLED("A000133", "用户已被禁用"),

    // ========== 一级宏观错误码 系统执行出错 ==========
    SERVICE_ERROR("B000001", "系统执行出错"),
    // ========== 二级宏观错误码 系统执行超时与安全底座 ==========
    SERVICE_TIMEOUT_ERROR("B000100", "系统执行超时"),
    DATA_ENCRYPT_ERROR("B000214", "数据加密失败"),
    DATA_DECRYPT_ERROR("B000215", "数据解密失败"),
    DATA_HASH_ERROR("B000216", "数据哈希失败"),
    TENANT_CONTEXT_MISMATCH("B000338", "租户上下文已变化，请刷新后重试"),
    COST_BUDGET_UNAVAILABLE("B000802", "预算校验暂不可用，请稍后重试"),

    // ========== 一级宏观错误码 调用第三方服务出错 ==========
    REMOTE_ERROR("C000001", "调用第三方服务出错");

    private final String code;

    private final String message;

    BaseErrorCode(String code, String message) {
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
