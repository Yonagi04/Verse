package com.yonagi.verse.modules.billing.infra.provider;

import com.alibaba.fastjson2.JSON;
import com.alipay.api.AlipayApiException;
import com.alipay.api.AlipayClient;
import com.alipay.api.AlipayConfig;
import com.alipay.api.DefaultAlipayClient;
import com.alipay.api.domain.AccessParams;
import com.alipay.api.domain.AgreementParams;
import com.alipay.api.domain.AlipayTradeCloseModel;
import com.alipay.api.domain.AlipayTradeFastpayRefundQueryModel;
import com.alipay.api.domain.AlipayTradePagePayModel;
import com.alipay.api.domain.AlipayTradePayModel;
import com.alipay.api.domain.AlipayTradeQueryModel;
import com.alipay.api.domain.AlipayTradeRefundModel;
import com.alipay.api.domain.AlipayUserAgreementPageSignModel;
import com.alipay.api.domain.AlipayUserAgreementQueryModel;
import com.alipay.api.domain.AlipayUserAgreementUnsignModel;
import com.alipay.api.domain.PeriodRuleParams;
import com.alipay.api.internal.util.AlipaySignature;
import com.alipay.api.request.AlipayTradeCloseRequest;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradePagePayRequest;
import com.alipay.api.request.AlipayTradePayRequest;
import com.alipay.api.request.AlipayTradeQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.request.AlipayUserAgreementPageSignRequest;
import com.alipay.api.request.AlipayUserAgreementQueryRequest;
import com.alipay.api.request.AlipayUserAgreementUnsignRequest;
import com.alipay.api.response.AlipayTradeCloseResponse;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradePagePayResponse;
import com.alipay.api.response.AlipayTradePayResponse;
import com.alipay.api.response.AlipayTradeQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.alipay.api.response.AlipayUserAgreementPageSignResponse;
import com.alipay.api.response.AlipayUserAgreementQueryResponse;
import com.alipay.api.response.AlipayUserAgreementUnsignResponse;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.billing.domain.BillingCurrency;
import com.yonagi.verse.modules.billing.domain.BillingErrorCodeEnum;
import com.yonagi.verse.modules.billing.domain.BillingMoneyConverter;
import com.yonagi.verse.modules.billing.domain.CheckoutType;
import com.yonagi.verse.modules.billing.domain.PaymentProviderType;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayAgreementQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayCloseOutcome;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayOrderQueryResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayPaymentState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRecurringChargeResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundQueryCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayRefundState;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionCheckoutResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewaySubscriptionWebhookData;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindCommand;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayUnbindResult;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAck;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookAction;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookEvent;
import com.yonagi.verse.modules.billing.domain.gateway.GatewayWebhookRequest;
import com.yonagi.verse.modules.billing.domain.gateway.RecurringPaymentGateway;
import com.yonagi.verse.modules.billing.domain.gateway.WebhookVerificationException;
import com.yonagi.verse.modules.billing.infra.config.BillingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 支付宝电脑网站支付与商家周期扣款（SIGN_THEN_PAY）适配器（纯配置驱动，代码层零环境感知）。
 */
@Slf4j
@Component
public class AlipayPaymentGateway implements RecurringPaymentGateway {

    public static final String SIGN_MODE_SIGN_THEN_PAY = "SIGN_THEN_PAY";

    private static final String SIGN_TYPE = "RSA2";
    private static final String FORMAT_JSON = "json";
    private static final String CHARSET_UTF8 = "UTF-8";
    private static final String PRODUCT_CODE = "FAST_INSTANT_TRADE_PAY";
    private static final String PC_SIGN_ACCESS_CHANNEL = "QRCODE";
    private static final String CONTENT_TYPE_PLAIN = "text/plain;charset=UTF-8";
    private static final String NOTIFY_TYPE_USER_SIGN = "dut_user_sign";
    private static final String NOTIFY_TYPE_USER_UNSIGN = "dut_user_unsign";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ALIPAY_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> RETRYABLE_REFUND_SUB_CODES = Set.of(
            "ACQ.SYSTEM_ERROR", "ACQ.CONTEXT_INCONSISTENT");
    private static final Set<String> VERIFY_FIRST_REFUND_SUB_CODES = Set.of(
            "ACQ.TRADE_HAS_CLOSE", "ACQ.TRADE_HAS_FINISHED", "ACQ.REFUND_AMT_HAS_EXCEED_STILL_REFUNDABLE_AMT");
    private static final Set<String> AGREEMENT_UNBOUND_SUB_CODES = Set.of(
            "ACQ.USER_NOT_SIGN",
            "ACQ.AGREEMENT_NOT_EXIST",
            "ACQ.AGREEMENT_INVALID",
            "ACQ.AGREEMENT_STATUS_ERROR",
            "ACQ.USER_AGREEMENT_NOT_EXIST",
            "USER_AGREEMENT_NOT_EXIST",
            "AGREEMENT_NOT_EXIST",
            "USER_NOT_SIGN",
            "AGREEMENT_NOT_SIGNED",
            "UNSIGN_ERROR_NOT_SIGN");
    private static final Set<String> RETRYABLE_CHARGE_SUB_CODES = Set.of(
            "ACQ.SYSTEM_ERROR", "ACQ.CONTEXT_INCONSISTENT", "ACQ.TRADE_STATUS_ERROR");

    private final BillingProperties properties;
    private volatile AlipayClient cachedClient;

    @Autowired
    public AlipayPaymentGateway(BillingProperties properties) {
        this.properties = properties;
        validateProxyIfPresent();
    }

    /** 单测注入替身客户端用构造器。 */
    AlipayPaymentGateway(BillingProperties properties, AlipayClient clientOverride) {
        this.properties = properties;
        this.cachedClient = clientOverride;
        validateProxyIfPresent();
    }

    @Override
    public PaymentProviderType provider() {
        return PaymentProviderType.ALIPAY;
    }

    @Override
    public BillingCurrency currency() {
        BillingCurrency parsed = BillingCurrency.fromCode(properties.getProviders().getAlipay().getCurrency());
        return parsed == null ? BillingCurrency.CNY : parsed;
    }

    @Override
    public CheckoutType checkoutType() {
        return CheckoutType.REDIRECT_URL;
    }

    @Override
    public boolean isCheckoutEnabled() {
        return properties.isEnabled()
                && properties.getProviders().getAlipay().isEnabled()
                && isSettlementConfigured();
    }

    @Override
    public boolean isSettlementConfigured() {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        return hasText(cfg.getGatewayUrl())
                && hasText(cfg.getAppId())
                && hasText(cfg.getPrivateKey())
                && hasText(cfg.getAlipayPublicKey());
    }

    @Override
    public boolean isAutoRenewEnabled() {
        return isCheckoutEnabled()
                && properties.getAutoRenew().isEnabled()
                && properties.getProviders().getAlipay().isAutoRenewEnabled();
    }

    @Override
    public String autoRenewSignMode() {
        return SIGN_MODE_SIGN_THEN_PAY;
    }

    @Override
    public boolean supportsRemoteClose() {
        return true;
    }

    @Override
    public boolean guaranteesPreAuthRemoteClose() {
        return false;
    }

    @Override
    public GatewayCheckoutResult createCheckout(GatewayCheckoutCommand command) {
        AlipayTradePagePayRequest request = new AlipayTradePagePayRequest();
        request.setReturnUrl(command.returnUrl());
        request.setNotifyUrl(command.notifyUrl());

        AlipayTradePagePayModel model = new AlipayTradePagePayModel();
        model.setOutTradeNo(command.orderNo());
        model.setProductCode(PRODUCT_CODE);
        model.setTotalAmount(BillingMoneyConverter.minorToMajorString(command.amountMinor()));
        model.setSubject(command.subject());
        model.setTimeExpire(command.expiresAt().format(ALIPAY_TIME_FORMAT));
        request.setBizModel(model);

        try {
            // 使用 GET 方式本地加签直接生成跳转收银台 URL（无远程 HTTP 调用），消除 HTML 表单注入面。
            AlipayTradePagePayResponse response = client().pageExecute(request, "GET");
            if (response == null || !response.isSuccess() || !hasText(response.getBody())) {
                log.warn("alipay_checkout_failed orderNo={} code={} subCode={}",
                        command.orderNo(),
                        response == null ? null : response.getCode(),
                        response == null ? null : response.getSubCode());
                throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return new GatewayCheckoutResult(command.orderNo(), CheckoutType.REDIRECT_URL, response.getBody());
        } catch (AlipayApiException ex) {
            log.warn("alipay_checkout_exception orderNo={} errCode={}", command.orderNo(), ex.getErrCode(), ex);
            throw new ClientException("支付宝创建支付链接失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    @Override
    public GatewaySubscriptionCheckoutResult createSubscriptionCheckout(GatewaySubscriptionCheckoutCommand command) {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        AlipayUserAgreementPageSignRequest request = buildAgreementPageSignRequest(command, cfg);
        try {
            AlipayUserAgreementPageSignResponse response = client().pageExecute(request, "GET");
            if (response == null || !response.isSuccess() || !hasText(response.getBody())) {
                log.warn("alipay_agreement_sign_failed orderNo={} subNo={} code={} subCode={}",
                        command.orderNo(), command.subscriptionNo(),
                        response == null ? null : response.getCode(),
                        response == null ? null : response.getSubCode());
                throw new ClientException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
            }
            return new GatewaySubscriptionCheckoutResult(
                    command.subscriptionNo(), null, CheckoutType.REDIRECT_URL, response.getBody());
        } catch (AlipayApiException ex) {
            log.warn("alipay_agreement_sign_exception orderNo={} subNo={} errCode={}",
                    command.orderNo(), command.subscriptionNo(), ex.getErrCode(), ex);
            throw new ClientException("支付宝创建周期扣款签约链接失败", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
    }

    static AlipayUserAgreementPageSignRequest buildAgreementPageSignRequest(
            GatewaySubscriptionCheckoutCommand command,
            BillingProperties.Alipay cfg) {
        AlipayUserAgreementPageSignRequest request = new AlipayUserAgreementPageSignRequest();
        request.setReturnUrl(command.returnUrl());
        request.setNotifyUrl(command.notifyUrl());

        AccessParams accessParams = new AccessParams();
        accessParams.setChannel(PC_SIGN_ACCESS_CHANNEL);

        PeriodRuleParams periodRuleParams = new PeriodRuleParams();
        periodRuleParams.setPeriodType("MONTH");
        periodRuleParams.setPeriod(1L);
        periodRuleParams.setExecuteTime(command.alipayExecuteDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
        periodRuleParams.setSingleAmount(BillingMoneyConverter.minorToMajorString(command.recurringAmountMinor()));

        AlipayUserAgreementPageSignModel model = new AlipayUserAgreementPageSignModel();
        model.setPersonalProductCode(cfg.getAutoRenewPersonalProductCode());
        model.setProductCode(cfg.getAutoRenewProductCode());
        model.setSignScene(cfg.getSignScene());
        model.setExternalAgreementNo(command.subscriptionNo());
        model.setAccessParams(accessParams);
        model.setPeriodRuleParams(periodRuleParams);
        request.setBizModel(model);
        return request;
    }

    @Override
    public GatewayWebhookEvent parseAndVerifyWebhook(GatewayWebhookRequest request) {
        if (!isSettlementConfigured()) {
            throw new WebhookVerificationException(400, "PROVIDER_NOT_CONFIGURED", "支付宝未配置结算凭据");
        }
        Map<String, String> params;
        try {
            params = FormUrlEncodedDecoder.decode(request.rawBody(), request.characterEncoding());
        } catch (IllegalArgumentException ex) {
            throw new WebhookVerificationException(400, "MALFORMED_FORM", "支付宝回调表单解析失败");
        }
        if (params.isEmpty() || !hasText(params.get("sign"))) {
            throw new WebhookVerificationException(400, "MISSING_SIGNATURE", "支付宝回调缺少签名");
        }

        String charset = hasText(params.get("charset")) ? params.get("charset").trim() : CHARSET_UTF8;
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        boolean verified;
        try {
            verified = AlipaySignature.rsaCheckV1(params, cfg.getAlipayPublicKey().trim(), charset, SIGN_TYPE);
        } catch (AlipayApiException ex) {
            throw new WebhookVerificationException(400, "SIGNATURE_VERIFY_ERROR", "支付宝验签异常");
        }
        if (!verified) {
            throw new WebhookVerificationException(400, "INVALID_SIGNATURE", "支付宝异步通知签名校验失败");
        }
        return normalizeVerifiedParams(params, cfg, currency());
    }

    /** 验签通过后按 notify_type 分流协议通知（无 seller_id）与交易通知（校验 seller_id）。 */
    static GatewayWebhookEvent normalizeVerifiedParams(Map<String, String> params,
                                                       BillingProperties.Alipay cfg,
                                                       BillingCurrency currency) {
        String appId = params.get("app_id");
        if (!cfg.getAppId().trim().equals(appId)) {
            throw new WebhookVerificationException(400, "APP_ID_MISMATCH", "支付宝 app_id 与当前配置不匹配");
        }
        String notifyId = params.get("notify_id");
        if (!hasText(notifyId)) {
            throw new WebhookVerificationException(400, "MISSING_NOTIFY_ID", "支付宝通知缺少 notify_id");
        }

        String notifyType = blankToNull(params.get("notify_type"));
        if (NOTIFY_TYPE_USER_SIGN.equalsIgnoreCase(notifyType)) {
            return buildAgreementSignEvent(notifyId.trim(), params);
        }
        if (NOTIFY_TYPE_USER_UNSIGN.equalsIgnoreCase(notifyType)) {
            return buildAgreementUnsignEvent(notifyId.trim(), params);
        }

        if (hasText(cfg.getSellerId()) && !cfg.getSellerId().trim().equals(params.get("seller_id"))) {
            throw new WebhookVerificationException(400, "SELLER_ID_MISMATCH", "支付宝 seller_id 与当前配置不匹配");
        }

        String tradeStatus = params.getOrDefault("trade_status", "");
        String outTradeNo = blankToNull(params.get("out_trade_no"));
        String tradeNo = blankToNull(params.get("trade_no"));
        GatewayWebhookAction action = mapTradeStatusToAction(tradeStatus);

        Long paidAmountMinor = null;
        if (action == GatewayWebhookAction.PAID) {
            String totalAmount = params.get("total_amount");
            try {
                paidAmountMinor = BillingMoneyConverter.majorStringToMinorExact(totalAmount);
            } catch (IllegalArgumentException ex) {
                throw new WebhookVerificationException(400, "INVALID_AMOUNT", "支付宝回调金额格式非法");
            }
        }
        LocalDateTime paidAt = parseAlipayTime(params.get("gmt_payment"));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("notifyType", notifyType);
        summary.put("tradeStatus", tradeStatus);
        summary.put("outTradeNo", outTradeNo);
        summary.put("tradeNo", tradeNo);
        summary.put("totalAmount", params.get("total_amount"));
        summary.put("gmtPayment", params.get("gmt_payment"));

        return new GatewayWebhookEvent(
                notifyId.trim(),
                tradeStatus.isEmpty() ? "UNKNOWN" : tradeStatus,
                action,
                outTradeNo,
                outTradeNo,
                tradeNo,
                paidAmountMinor,
                action == GatewayWebhookAction.PAID ? currency.name() : null,
                paidAt,
                JSON.toJSONString(summary));
    }

    private static GatewayWebhookEvent buildAgreementSignEvent(String notifyId, Map<String, String> params) {
        String externalAgreementNo = blankToNull(params.get("external_agreement_no"));
        String agreementNo = blankToNull(params.get("agreement_no"));
        String status = blankToNull(params.get("status"));
        String customerId = blankToNull(params.get("alipay_user_id"));
        if (customerId == null) {
            customerId = blankToNull(params.get("alipay_open_id"));
        }
        LocalDateTime signTime = parseAlipayTime(params.get("sign_time"));
        boolean activeSign = (status == null || "NORMAL".equalsIgnoreCase(status)) && agreementNo != null;
        GatewayWebhookAction action = activeSign
                ? GatewayWebhookAction.SUBSCRIPTION_SIGNED : GatewayWebhookAction.IGNORED;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("notifyType", NOTIFY_TYPE_USER_SIGN);
        summary.put("externalAgreementNo", externalAgreementNo);
        summary.put("agreementNo", agreementNo);
        summary.put("status", status);
        summary.put("signTime", params.get("sign_time"));

        GatewaySubscriptionWebhookData subData = new GatewaySubscriptionWebhookData(
                externalAgreementNo,
                agreementNo,
                customerId,
                null,
                null,
                null,
                null,
                null,
                status == null ? "NORMAL" : status,
                null,
                null);

        return new GatewayWebhookEvent(
                notifyId,
                NOTIFY_TYPE_USER_SIGN,
                action,
                null,
                externalAgreementNo,
                null,
                null,
                null,
                signTime,
                JSON.toJSONString(summary),
                subData);
    }

    private static GatewayWebhookEvent buildAgreementUnsignEvent(String notifyId, Map<String, String> params) {
        String externalAgreementNo = blankToNull(params.get("external_agreement_no"));
        String agreementNo = blankToNull(params.get("agreement_no"));
        String status = blankToNull(params.get("status"));
        String customerId = blankToNull(params.get("alipay_user_id"));
        if (customerId == null) {
            customerId = blankToNull(params.get("alipay_open_id"));
        }
        LocalDateTime unsignTime = parseAlipayTime(params.get("unsign_time"));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("notifyType", NOTIFY_TYPE_USER_UNSIGN);
        summary.put("externalAgreementNo", externalAgreementNo);
        summary.put("agreementNo", agreementNo);
        summary.put("status", status == null ? "UNSIGN" : status);
        summary.put("unsignTime", params.get("unsign_time"));

        GatewaySubscriptionWebhookData subData = new GatewaySubscriptionWebhookData(
                externalAgreementNo,
                agreementNo,
                customerId,
                null,
                null,
                null,
                null,
                null,
                status == null ? "UNSIGN" : status,
                null,
                null);

        return new GatewayWebhookEvent(
                notifyId,
                NOTIFY_TYPE_USER_UNSIGN,
                GatewayWebhookAction.SUBSCRIPTION_DELETED,
                null,
                externalAgreementNo,
                null,
                null,
                null,
                unsignTime,
                JSON.toJSONString(summary),
                subData);
    }

    @Override
    public GatewayAgreementQueryResult queryAgreement(String subscriptionNo, String providerSubscriptionId) {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        AlipayUserAgreementQueryRequest request = new AlipayUserAgreementQueryRequest();
        AlipayUserAgreementQueryModel model = new AlipayUserAgreementQueryModel();
        model.setPersonalProductCode(cfg.getAutoRenewPersonalProductCode());
        model.setSignScene(cfg.getSignScene());
        if (hasText(providerSubscriptionId)) {
            model.setAgreementNo(providerSubscriptionId.trim());
        } else {
            model.setExternalAgreementNo(subscriptionNo);
        }
        request.setBizModel(model);

        try {
            AlipayUserAgreementQueryResponse response = client().execute(request);
            if (response == null) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            return parseAgreementQueryResponse(response);
        } catch (AlipayApiException ex) {
            log.warn("alipay_agreement_query_exception subNo={} errCode={}", subscriptionNo, ex.getErrCode(), ex);
            throw new ServerException("查询支付宝免密协议失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    static GatewayAgreementQueryResult parseAgreementQueryResponse(AlipayUserAgreementQueryResponse response) {
        if (!isAlipayApiSuccess(response)) {
            String subCode = blankToNull(response.getSubCode());
            if (subCode != null && AGREEMENT_UNBOUND_SUB_CODES.contains(subCode)) {
                return new GatewayAgreementQueryResult(
                        GatewayAgreementQueryResult.AgreementState.NOT_FOUND,
                        null, null, null, null, null, subCode);
            }
            throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
        String status = blankToNull(response.getStatus());
        GatewayAgreementQueryResult.AgreementState state;
        if ("NORMAL".equalsIgnoreCase(status)) {
            state = GatewayAgreementQueryResult.AgreementState.ACTIVE;
        } else if ("UNSIGN".equalsIgnoreCase(status) || "STOP".equalsIgnoreCase(status)) {
            state = GatewayAgreementQueryResult.AgreementState.CANCELED;
        } else {
            state = GatewayAgreementQueryResult.AgreementState.NOT_FOUND;
        }
        String customerId = blankToNull(response.getPrincipalId());
        if (customerId == null) {
            customerId = blankToNull(response.getPrincipalOpenId());
        }
        return new GatewayAgreementQueryResult(
                state,
                blankToNull(response.getAgreementNo()),
                customerId,
                null,
                null,
                null,
                status);
    }

    @Override
    public GatewayRecurringChargeResult chargeRecurring(GatewayRecurringChargeCommand command) {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        AlipayTradePayRequest request = new AlipayTradePayRequest();
        if (hasText(command.notifyUrl())) {
            request.setNotifyUrl(command.notifyUrl());
        }

        AgreementParams agreementParams = new AgreementParams();
        agreementParams.setAgreementNo(command.providerSubscriptionId());

        AlipayTradePayModel model = new AlipayTradePayModel();
        model.setOutTradeNo(command.orderNo());
        model.setProductCode(cfg.getAutoRenewProductCode());
        model.setSubject(command.subject());
        model.setTotalAmount(BillingMoneyConverter.minorToMajorString(command.amountMinor()));
        model.setAgreementParams(agreementParams);
        if (hasText(cfg.getSellerId())) {
            model.setSellerId(cfg.getSellerId().trim());
        }
        request.setBizModel(model);

        try {
            AlipayTradePayResponse response = client().execute(request);
            return classifyTradePayResponse(response, command, currency());
        } catch (AlipayApiException ex) {
            log.warn("alipay_recurring_charge_exception orderNo={} subNo={} errCode={}",
                    command.orderNo(), command.subscriptionNo(), ex.getErrCode(), ex);
            return GatewayRecurringChargeResult.unknownPendingQuery(
                    hasText(ex.getErrCode()) ? ex.getErrCode() : "ALIPAY_API_EXCEPTION",
                    truncate(ex.getErrMsg(), 200));
        }
    }

    static GatewayRecurringChargeResult classifyTradePayResponse(AlipayTradePayResponse response,
                                                                 GatewayRecurringChargeCommand command,
                                                                 BillingCurrency currency) {
        if (response == null) {
            return GatewayRecurringChargeResult.unknownPendingQuery("ALIPAY_NULL_RESPONSE", "支付宝扣款应答为空");
        }
        // AlipayResponse.isSuccess() 仅判断 subCode 为空；10003（处理中）等非 10000 网关码同样无 subCode，必须优先识别。
        if ("10003".equals(blankToNull(response.getCode()))) {
            return GatewayRecurringChargeResult.unknownPendingQuery("10003", "支付宝扣款处理中，待查单核实");
        }
        if (isAlipayApiSuccess(response)) {
            long paidMinor = command.amountMinor();
            if (hasText(response.getTotalAmount())) {
                paidMinor = BillingMoneyConverter.majorStringToMinorExact(response.getTotalAmount());
            }
            return GatewayRecurringChargeResult.paid(
                    blankToNull(response.getTradeNo()),
                    null,
                    paidMinor,
                    currency.name(),
                    toLocalDateTime(response.getGmtPayment()),
                    null,
                    null);
        }
        String subCode = blankToNull(response.getSubCode());
        String subMsg = truncate(response.getSubMsg(), 200);
        if (subCode != null && AGREEMENT_UNBOUND_SUB_CODES.contains(subCode)) {
            return GatewayRecurringChargeResult.unboundOnProvider(subCode, subMsg);
        }
        // ACQ.TRADE_HAS_SUCCESS / ACQ.TRADE_HAS_CLOSE 表示同商户单号已在支付宝侧落定，必须先走查单核实严禁直接误杀关单。
        if ("ACQ.TRADE_HAS_SUCCESS".equals(subCode) || "ACQ.TRADE_HAS_CLOSE".equals(subCode)) {
            return GatewayRecurringChargeResult.unknownPendingQuery(subCode, subMsg);
        }
        if ("ACQ.BEYOND_PAY_RESTRICTION".equals(subCode)) {
            log.error("alipay_recurring_charge_beyond_pay_restriction orderNo={} subNo={} amountMinor={} subMsg={}",
                    command.orderNo(), command.subscriptionNo(), command.amountMinor(), subMsg);
            return GatewayRecurringChargeResult.failedPayment(subCode, subMsg);
        }
        if (subCode == null || RETRYABLE_CHARGE_SUB_CODES.contains(subCode) || isRetryableSubCode(subCode)) {
            return GatewayRecurringChargeResult.unknownPendingQuery(
                    subCode == null ? "ALIPAY_UNKNOWN" : subCode, subMsg);
        }
        return GatewayRecurringChargeResult.failedPayment(subCode, subMsg);
    }

    @Override
    public GatewayUnbindResult unbindSubscription(GatewayUnbindCommand command) {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        AlipayUserAgreementUnsignRequest request = new AlipayUserAgreementUnsignRequest();
        AlipayUserAgreementUnsignModel model = new AlipayUserAgreementUnsignModel();
        model.setPersonalProductCode(cfg.getAutoRenewPersonalProductCode());
        model.setSignScene(cfg.getSignScene());
        if (hasText(command.providerSubscriptionId())) {
            model.setAgreementNo(command.providerSubscriptionId().trim());
        } else {
            model.setExternalAgreementNo(command.subscriptionNo());
        }
        request.setBizModel(model);

        try {
            AlipayUserAgreementUnsignResponse response = client().execute(request);
            if (response == null) {
                return GatewayUnbindResult.retryableError("ALIPAY_NULL_RESPONSE", "支付宝解约应答为空");
            }
            if (isAlipayApiSuccess(response)) {
                return GatewayUnbindResult.confirmed();
            }
            String subCode = blankToNull(response.getSubCode());
            if (subCode != null && AGREEMENT_UNBOUND_SUB_CODES.contains(subCode)) {
                return GatewayUnbindResult.alreadyUnbound();
            }
            log.warn("alipay_agreement_unsign_failed subNo={} code={} subCode={}",
                    command.subscriptionNo(), response.getCode(), subCode);
            return GatewayUnbindResult.retryableError(
                    subCode == null ? "ALIPAY_UNSIGN_FAILED" : subCode, truncate(response.getSubMsg(), 200));
        } catch (AlipayApiException ex) {
            log.warn("alipay_agreement_unsign_exception subNo={} errCode={}",
                    command.subscriptionNo(), ex.getErrCode(), ex);
            return GatewayUnbindResult.retryableError(
                    hasText(ex.getErrCode()) ? ex.getErrCode() : "ALIPAY_API_EXCEPTION",
                    truncate(ex.getErrMsg(), 200));
        }
    }

    @Override
    public GatewayOrderQueryResult queryOrder(String orderNo, String providerSessionId, String providerTradeNo) {
        AlipayTradeQueryRequest request = new AlipayTradeQueryRequest();
        AlipayTradeQueryModel model = new AlipayTradeQueryModel();
        model.setOutTradeNo(orderNo);
        if (hasText(providerTradeNo)) {
            model.setTradeNo(providerTradeNo);
        }
        request.setBizModel(model);

        try {
            AlipayTradeQueryResponse response = client().execute(request);
            if (response == null) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            if (!isAlipayApiSuccess(response)) {
                if ("ACQ.TRADE_NOT_EXIST".equals(response.getSubCode())) {
                    return new GatewayOrderQueryResult(
                            GatewayPaymentState.NOT_FOUND, null, null, null, null, response.getSubCode());
                }
                log.warn("alipay_query_failed orderNo={} code={} subCode={}",
                        orderNo, response.getCode(), response.getSubCode());
                throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            String tradeStatus = response.getTradeStatus();
            GatewayPaymentState state = mapTradeStatusToQueryState(tradeStatus);
            Long paidMinor = null;
            if (state == GatewayPaymentState.PAID && hasText(response.getTotalAmount())) {
                paidMinor = BillingMoneyConverter.majorStringToMinorExact(response.getTotalAmount());
            }
            LocalDateTime paidAt = toLocalDateTime(response.getSendPayDate());
            return new GatewayOrderQueryResult(
                    state,
                    blankToNull(response.getTradeNo()),
                    paidMinor,
                    state == GatewayPaymentState.PAID ? currency().name() : null,
                    paidAt,
                    tradeStatus);
        } catch (AlipayApiException ex) {
            log.warn("alipay_query_exception orderNo={} errCode={}", orderNo, ex.getErrCode(), ex);
            throw new ServerException("查询支付宝订单失败", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
    }

    @Override
    public GatewayCloseOutcome closeOrder(String orderNo, String providerSessionId) {
        AlipayTradeCloseRequest request = new AlipayTradeCloseRequest();
        AlipayTradeCloseModel model = new AlipayTradeCloseModel();
        model.setOutTradeNo(orderNo);
        request.setBizModel(model);
        try {
            AlipayTradeCloseResponse response = client().execute(request);
            if (response == null) {
                return GatewayCloseOutcome.FAILED;
            }
            if (isAlipayApiSuccess(response)) {
                return GatewayCloseOutcome.CLOSED_CONFIRMED;
            }
            String subCode = response.getSubCode();
            if ("ACQ.TRADE_NOT_EXIST".equals(subCode)) {
                return GatewayCloseOutcome.NOT_FOUND_ON_PROVIDER;
            }
            log.warn("alipay_close_rejected orderNo={} code={} subCode={}", orderNo, response.getCode(), subCode);
            return GatewayCloseOutcome.FAILED;
        } catch (AlipayApiException ex) {
            log.warn("alipay_close_exception orderNo={} errCode={}", orderNo, ex.getErrCode(), ex);
            return GatewayCloseOutcome.FAILED;
        }
    }

    @Override
    public GatewayRefundResult refundOrder(GatewayRefundCommand command) {
        AlipayTradeRefundRequest request = new AlipayTradeRefundRequest();
        AlipayTradeRefundModel model = new AlipayTradeRefundModel();
        model.setOutTradeNo(command.orderNo());
        if (hasText(command.targetProviderTradeNo())) {
            model.setTradeNo(command.targetProviderTradeNo().trim());
        }
        model.setRefundAmount(BillingMoneyConverter.minorToMajorString(command.refundAmountMinor()));
        model.setOutRequestNo(command.refundNo());
        model.setRefundReason("Verse 自动原路退款: " + command.reasonCode());
        request.setBizModel(model);

        AlipayTradeRefundResponse response;
        try {
            response = client().execute(request);
        } catch (AlipayApiException ex) {
            log.warn("alipay_refund_exception orderNo={} refundNo={} errCode={}",
                    command.orderNo(), command.refundNo(), ex.getErrCode(), ex);
            throw new ServerException("调用支付宝退款接口异常", ex, BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }
        if (response == null) {
            throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }

        AlipayRefundClassification classified = classifyRefundResponse(response, command.refundAmountMinor());
        if (classified.action() == AlipayRefundAction.RETURN_RESULT) {
            return classified.result();
        }
        if (classified.action() == AlipayRefundAction.THROW_RETRYABLE) {
            log.warn("alipay_refund_retryable orderNo={} refundNo={} subCode={}",
                    command.orderNo(), command.refundNo(), response.getSubCode());
            throw new ServerException(BillingErrorCodeEnum.BILLING_GATEWAY_ERROR);
        }

        // fund_change=N 或 TRADE_HAS_CLOSE 等需先通过 fastpay.refund.query 核实本笔 out_request_no。
        GatewayRefundResult queried = queryRefund(new GatewayRefundQueryCommand(
                command.orderNo(), command.targetProviderTradeNo(), command.refundNo(),
                blankToNull(response.getRefundSettlementId()), command.refundAmountMinor()));
        if (queried.state() == GatewayRefundState.SUCCEEDED || queried.state() == GatewayRefundState.FAILED_TERMINAL) {
            return queried;
        }
        if (classified.action() == AlipayRefundAction.VERIFY_FUND_CHANGE_N) {
            // 支付宝退款存在约 10s 同步时延：fund_change=N 查单尚未成功时强制返 PROCESSING，禁止同次重发 refundOrder。
            return GatewayRefundResult.processing(
                    blankToNull(response.getRefundSettlementId()), "ALIPAY_FUND_CHANGE_N_PENDING_VERIFY");
        }
        return GatewayRefundResult.failedTerminal(
                hasText(response.getSubCode()) ? response.getSubCode().trim() : "ALIPAY_REFUND_REJECTED",
                truncate(response.getSubMsg(), 255));
    }

    @Override
    public GatewayRefundResult queryRefund(GatewayRefundQueryCommand command) {
        AlipayTradeFastpayRefundQueryRequest request = new AlipayTradeFastpayRefundQueryRequest();
        AlipayTradeFastpayRefundQueryModel model = new AlipayTradeFastpayRefundQueryModel();
        model.setOutTradeNo(command.orderNo());
        if (hasText(command.targetProviderTradeNo())) {
            model.setTradeNo(command.targetProviderTradeNo().trim());
        }
        model.setOutRequestNo(command.refundNo());
        model.setQueryOptions(List.of("gmt_refund_pay"));
        request.setBizModel(model);

        AlipayTradeFastpayRefundQueryResponse response;
        try {
            response = client().execute(request);
        } catch (AlipayApiException ex) {
            log.warn("alipay_refund_query_exception orderNo={} refundNo={} errCode={}",
                    command.orderNo(), command.refundNo(), ex.getErrCode(), ex);
            throw new ServerException("查询支付宝退款状态异常", ex, BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
        if (response == null) {
            throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
        }
        return parseRefundQueryResponse(response, command.expectedAmountMinor());
    }

    static AlipayRefundClassification classifyRefundResponse(AlipayTradeRefundResponse response,
                                                             long expectedAmountMinor) {
        if (isAlipayApiSuccess(response)) {
            if ("Y".equalsIgnoreCase(response.getFundChange())) {
                if (hasText(response.getRefundFee())) {
                    long actualMinor = BillingMoneyConverter.majorStringToMinorExact(response.getRefundFee());
                    if (actualMinor != expectedAmountMinor) {
                        return new AlipayRefundClassification(AlipayRefundAction.RETURN_RESULT,
                                GatewayRefundResult.failedTerminal("REFUND_AMOUNT_MISMATCH",
                                        "支付宝返回退款金额与实付不一致"));
                    }
                }
                return new AlipayRefundClassification(AlipayRefundAction.RETURN_RESULT,
                        GatewayRefundResult.succeeded(
                                blankToNull(response.getRefundSettlementId()),
                                toLocalDateTime(response.getGmtRefundPay())));
            }
            return new AlipayRefundClassification(AlipayRefundAction.VERIFY_FUND_CHANGE_N, null);
        }

        String subCode = blankToNull(response.getSubCode());
        if (isRetryableSubCode(subCode)) {
            return new AlipayRefundClassification(AlipayRefundAction.THROW_RETRYABLE, null);
        }
        if (subCode != null && VERIFY_FIRST_REFUND_SUB_CODES.contains(subCode)) {
            return new AlipayRefundClassification(AlipayRefundAction.VERIFY_THEN_TERMINAL, null);
        }
        return new AlipayRefundClassification(AlipayRefundAction.RETURN_RESULT,
                GatewayRefundResult.failedTerminal(
                        subCode == null ? "ALIPAY_REFUND_FAILED" : subCode,
                        truncate(response.getSubMsg(), 255)));
    }

    static GatewayRefundResult parseRefundQueryResponse(AlipayTradeFastpayRefundQueryResponse response,
                                                        long expectedAmountMinor) {
        if (!isAlipayApiSuccess(response)) {
            String subCode = blankToNull(response.getSubCode());
            if (isRetryableSubCode(subCode)) {
                throw new ServerException(BillingErrorCodeEnum.BILLING_SYNC_FAILED);
            }
            return GatewayRefundResult.failedTerminal(
                    subCode == null ? "ALIPAY_REFUND_QUERY_FAILED" : subCode,
                    truncate(response.getSubMsg(), 255));
        }

        String refundStatus = blankToNull(response.getRefundStatus());
        String refundAmount = blankToNull(response.getRefundAmount());
        if ("REFUND_SUCCESS".equalsIgnoreCase(refundStatus)) {
            if (refundAmount != null) {
                long actualMinor = BillingMoneyConverter.majorStringToMinorExact(refundAmount);
                if (actualMinor != expectedAmountMinor) {
                    return GatewayRefundResult.failedTerminal("REFUND_AMOUNT_MISMATCH",
                            "支付宝退款查询金额与预期实付不一致");
                }
            }
            return GatewayRefundResult.succeeded(
                    blankToNull(response.getRefundSettlementId()),
                    toLocalDateTime(response.getGmtRefundPay()));
        }
        if (refundStatus == null && refundAmount == null) {
            return GatewayRefundResult.notFound();
        }
        return GatewayRefundResult.processing(
                blankToNull(response.getRefundSettlementId()),
                refundStatus == null ? "ALIPAY_REFUND_PROCESSING" : refundStatus);
    }

    private static boolean isRetryableSubCode(String subCode) {
        if (subCode == null) {
            return true;
        }
        if (RETRYABLE_REFUND_SUB_CODES.contains(subCode)) {
            return true;
        }
        String lower = subCode.toLowerCase(Locale.ROOT);
        return lower.startsWith("isp.") || lower.startsWith("aop.");
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    enum AlipayRefundAction {
        RETURN_RESULT,
        VERIFY_FUND_CHANGE_N,
        VERIFY_THEN_TERMINAL,
        THROW_RETRYABLE
    }

    record AlipayRefundClassification(AlipayRefundAction action, GatewayRefundResult result) {
    }

    @Override
    public GatewayWebhookAck ackSuccess() {
        return new GatewayWebhookAck(200, CONTENT_TYPE_PLAIN, "success");
    }

    @Override
    public GatewayWebhookAck ackFailure(int httpStatus, String reason) {
        return new GatewayWebhookAck(httpStatus, CONTENT_TYPE_PLAIN, "failure");
    }

    private AlipayClient client() throws AlipayApiException {
        AlipayClient local = cachedClient;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (cachedClient == null) {
                cachedClient = buildClient();
            }
            return cachedClient;
        }
    }

    private AlipayClient buildClient() throws AlipayApiException {
        BillingProperties.Alipay cfg = properties.getProviders().getAlipay();
        String serverUrl = BillingProperties.normalizeHttpBaseUrl(
                cfg.getGatewayUrl(), "verse.billing.providers.alipay.gateway-url");
        AlipayConfig config = new AlipayConfig();
        config.setServerUrl(serverUrl);
        config.setAppId(cfg.getAppId().trim());
        config.setPrivateKey(cfg.getPrivateKey().trim());
        config.setAlipayPublicKey(cfg.getAlipayPublicKey().trim());
        config.setFormat(FORMAT_JSON);
        config.setCharset(CHARSET_UTF8);
        config.setSignType(SIGN_TYPE);
        config.setConnectTimeout(Math.toIntExact(properties.getConnectTimeout().toMillis()));
        config.setReadTimeout(Math.toIntExact(properties.getReadTimeout().toMillis()));
        URI proxy = validateProxyIfPresent();
        if (proxy != null) {
            config.setProxyHost(proxy.getHost());
            config.setProxyPort(proxy.getPort());
        }
        return new DefaultAlipayClient(config);
    }

    /** 支付宝 SDK 仅支持 HTTP 代理，配置 SOCKS 协议时快速失败拒绝。 */
    final URI validateProxyIfPresent() {
        String proxyUrl = properties.effectiveProxyUrl(properties.getProviders().getAlipay().getProxyUrl());
        if (!hasText(proxyUrl)) {
            return null;
        }
        return BillingProperties.parseValidatedProxyUri(proxyUrl, false);
    }

    static GatewayWebhookAction mapTradeStatusToAction(String tradeStatus) {
        return switch (tradeStatus == null ? "" : tradeStatus) {
            case "TRADE_SUCCESS", "TRADE_FINISHED" -> GatewayWebhookAction.PAID;
            case "TRADE_CLOSED" -> GatewayWebhookAction.CLOSED;
            default -> GatewayWebhookAction.IGNORED;
        };
    }

    static GatewayPaymentState mapTradeStatusToQueryState(String tradeStatus) {
        return switch (tradeStatus == null ? "" : tradeStatus) {
            case "TRADE_SUCCESS", "TRADE_FINISHED" -> GatewayPaymentState.PAID;
            case "TRADE_CLOSED" -> GatewayPaymentState.CLOSED;
            default -> GatewayPaymentState.PENDING;
        };
    }

    private static LocalDateTime parseAlipayTime(String raw) {
        if (!hasText(raw)) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim(), ALIPAY_TIME_FORMAT);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static LocalDateTime toLocalDateTime(Date date) {
        if (date == null) {
            return null;
        }
        return LocalDateTime.ofInstant(date.toInstant(), SHANGHAI);
    }

    private static boolean isAlipayApiSuccess(com.alipay.api.AlipayResponse response) {
        return response != null
                && "10000".equals(blankToNull(response.getCode()))
                && response.isSuccess();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }
}
