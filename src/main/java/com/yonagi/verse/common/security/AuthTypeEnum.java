package com.yonagi.verse.common.security;

/**
 * 请求认证凭证类型枚举，用于明确区分控制台会话、LLM 推理密钥与开放平台密钥。
 */
public enum AuthTypeEnum {

    /** 控制台登录 JWT / 受限会话凭证。 */
    JWT,

    /** 租户内 LLM 推理数据面 API Key（sk_ 前缀）。 */
    API_KEY,

    /** 用户级开放平台管理凭证（vok_ 前缀）。 */
    OPENAPI_KEY
}
