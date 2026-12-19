package com.yonagi.verse.modules.billing.domain;

/**
 * 前端收银台交互方式枚举。
 */
public enum CheckoutType {

    /** 跳转至支付商托管收银台 URL（如支付宝电脑网站支付 GET 链接、Stripe Checkout URL）。 */
    REDIRECT_URL,

    /** 前端展示二维码供移动端扫码（预留供扫码类渠道使用）。 */
    QR_CODE
}
