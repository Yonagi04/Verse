package com.yonagi.verse.modules.billing.domain.gateway;

import java.util.Map;

/**
 * 支付异步回调原始报文值对象（与 {@code jakarta.servlet} 解耦）。
 *
 * @param providerPathKey   路径中的渠道标识
 * @param rawBody           经有界流截断读取后的原始字节体
 * @param contentType       请求 Content-Type
 * @param characterEncoding 请求字符编码（可空，默认 UTF-8）
 * @param headers           小写键名的 HTTP 请求头快照
 */
public record GatewayWebhookRequest(
        String providerPathKey,
        byte[] rawBody,
        String contentType,
        String characterEncoding,
        Map<String, String> headers) {
}
