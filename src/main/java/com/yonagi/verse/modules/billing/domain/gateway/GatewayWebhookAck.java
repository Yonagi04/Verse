package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 返回给支付渠道 Webhook 服务器的协议应答。
 *
 * @param httpStatus  HTTP 状态码（如 200、400、413、500）
 * @param contentType 响应媒体类型（如 {@code text/plain;charset=UTF-8} 或 {@code application/json;charset=UTF-8}）
 * @param body        协议约定的原始响应体
 */
public record GatewayWebhookAck(int httpStatus, String contentType, String body) {
}
