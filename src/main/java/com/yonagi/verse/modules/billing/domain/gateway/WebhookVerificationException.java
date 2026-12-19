package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * Webhook 验签失败或请求报文非法异常（映射为 HTTP 400 或 413，禁止重试伪造流量）。
 */
public class WebhookVerificationException extends RuntimeException {

    private final int httpStatus;
    private final String reasonCode;

    /** 构造默认 HTTP 400 的验签失败异常。 */
    public WebhookVerificationException(String reasonCode, String message) {
        this(400, reasonCode, message);
    }

    /** 构造指定 HTTP 状态码的回调拒绝异常。 */
    public WebhookVerificationException(int httpStatus, String reasonCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.reasonCode = reasonCode;
    }

    /** 返回建议响应给上游的 HTTP 状态码。 */
    public int httpStatus() {
        return httpStatus;
    }

    /** 返回脱敏的固定原因码（供日志与指标标签使用）。 */
    public String reasonCode() {
        return reasonCode;
    }
}
