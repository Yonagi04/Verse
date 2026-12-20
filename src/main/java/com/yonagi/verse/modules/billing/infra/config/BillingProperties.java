package com.yonagi.verse.modules.billing.infra.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * 支付计费模块统一配置属性（纯配置驱动，代码层不感知运行环境）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "verse.billing")
public class BillingProperties {

    /** 支付下单总开关（关闭后仅停新单，不影响已配置凭据渠道的在途订单回调与补偿）。 */
    private boolean enabled = false;

    /** 订单待支付超时时间（分钟）。 */
    private int orderExpireMinutes = 30;

    /** 上游支付渠道连接超时。 */
    private Duration connectTimeout = Duration.ofSeconds(5);

    /** 上游支付渠道读取超时。 */
    private Duration readTimeout = Duration.ofSeconds(15);

    /** 可选全局出站代理（单渠道未配置代理时回退使用）。 */
    private String proxyUrl;

    /** 服务端异步回调基础地址（例如 {@code https://api.example.com}），支付宝等渠道下单时拼装 notify_url。 */
    private String notifyBaseUrl;

    /** 支付完成后前端回跳基础地址（例如 {@code https://app.example.com}）。 */
    private String returnBaseUrl;

    /** Webhook 原始报文最大允许字节数（防恶意大报文 OOM）。 */
    private int webhookMaxBodyBytes = 262144;

    /** 创单租户级每分钟最大频次。 */
    private int createStartsPerMinute = 10;

    /** 补偿任务配置。 */
    private Compensation compensation = new Compensation();

    /** 回调历史清理任务配置。 */
    private WebhookCleanup webhookCleanup = new WebhookCleanup();

    /** 迟到/异常扣款自动原路退款配置。 */
    private AutoRefund autoRefund = new AutoRefund();

    /** 已关闭未建单订单的延迟迟到付款巡检配置。 */
    private PostCloseProbe postCloseProbe = new PostCloseProbe();

    /** 月付自动续费订阅、提醒与宽限期重试配置。 */
    private AutoRenew autoRenew = new AutoRenew();

    /** 多支付渠道配置。 */
    private Providers providers = new Providers();

    /** 校验某个有效代理地址的格式；允许 {@code http} 及可选 {@code socks/socks5}。 */
    public static URI parseValidatedProxyUri(String rawProxyUrl, boolean allowSocks) {
        if (rawProxyUrl == null || rawProxyUrl.isBlank()) {
            return null;
        }
        URI uri = URI.create(rawProxyUrl.trim());
        String scheme = Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT);
        boolean schemeOk = "http".equals(scheme)
                || (allowSocks && ("socks".equals(scheme) || "socks5".equals(scheme)));
        if (!schemeOk) {
            throw new IllegalArgumentException(allowSocks
                    ? "支付出站代理仅支持 http、socks 或 socks5 协议"
                    : "当前支付渠道出站代理仅支持 http 协议");
        }
        if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath() == null || uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("支付出站代理必须为合法的主机与端口地址，且不得包含凭据或路径");
        }
        return uri;
    }

    /** 校验 http/https 基础 URL 合法性并去除末尾斜杠。 */
    public static String normalizeHttpBaseUrl(String rawUrl, String fieldName) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("支付配置缺失必填地址: " + fieldName);
        }
        URI uri = URI.create(rawUrl.trim());
        String scheme = Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme))
                || uri.getHost() == null || uri.getHost().isBlank() || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("支付配置地址格式非法: " + fieldName);
        }
        String trimmed = rawUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** 合并解析指定渠道生效的出站代理地址（渠道级优先，缺省回退全局代理）。 */
    public String effectiveProxyUrl(String providerProxyUrl) {
        if (providerProxyUrl != null && !providerProxyUrl.isBlank()) {
            return providerProxyUrl.trim();
        }
        if (proxyUrl != null && !proxyUrl.isBlank()) {
            return proxyUrl.trim();
        }
        return null;
    }

    /** 补偿定时任务配置。 */
    @Data
    public static class Compensation {

        /** 是否启用补偿任务。 */
        private boolean enabled = true;

        /** 补偿调度固定间隔（毫秒）。 */
        private long fixedDelayMs = 30000L;

        /** 单阶段单轮最大扫描订单数。 */
        private int batchSize = 15;

        /** 单轮补偿最大墙钟时间预算（毫秒），防止阻塞共享维护调度池。 */
        private long runBudgetMs = 12000L;

        /** INIT 未知创单结果首次补偿宽限期（秒）。 */
        private long initUnknownGraceSeconds = 120L;

        /** PAID 滞留订单首次补偿宽限期（秒）。 */
        private long paidRetryGraceSeconds = 15L;
    }

    /** Webhook 历史事件清理配置。 */
    @Data
    public static class WebhookCleanup {

        /** 已处理/忽略回调事件保留天数。 */
        private int retentionDays = 180;

        /** 单批删除记录数上限。 */
        private int batchSize = 500;

        /** 单次定时清理最大删除总行数。 */
        private int maxRowsPerRun = 5000;
    }

    /** 自动原路退款配置（支持通过环境变量一键降级为人工审核）。 */
    @Data
    public static class AutoRefund {

        /** 是否开启异常/迟到付款自动原路退款（关闭后自动降级为 MANUAL_REQUIRED 人工处理）。 */
        private boolean enabled = true;

        /** 单笔退款自动尝试最大次数（超限转 MANUAL_REQUIRED 并触发告警）。 */
        private int maxAttempts = 8;

        /** 首次异步补偿兜底延迟（秒）。 */
        private long firstRetryDelaySeconds = 15L;

        /** 执行器抢占 PROCESSING 后的安全租约（秒，需覆盖查单+退款双外呼最大超时）。 */
        private long processingLeaseSeconds = 60L;
    }

    /** 关单时渠道尚未建单的延迟迟到付款巡检配置。 */
    @Data
    public static class PostCloseProbe {

        /** 是否开启关闭后延迟巡检。 */
        private boolean enabled = true;

        /** 订单过期时间之后的终检宽限分钟数。 */
        private int graceAfterExpireMinutes = 2;

        /** 连续网关异常时的绝对硬截止小时数（超时自动清空退出巡检）。 */
        private int hardStopAfterExpireHours = 24;
    }

    /** 月付自动续费订阅、提醒与宽限期重试配置。 */
    @Data
    public static class AutoRenew {

        /** 是否开放新增月付自动续费签约（关闭后仅停新签，不影响既有订阅回调、解绑、重试与补偿）。 */
        private boolean enabled = false;

        /** 是否启用自动续费定时调度作业。 */
        private boolean jobEnabled = true;

        /** 定时调度固定间隔（毫秒）。 */
        private long jobFixedDelayMs = 30000L;

        /** 远程解绑、扣款与重试单阶段每批扫描上限。 */
        private int batchSize = 20;

        /** T-7 / T-3 提醒每批扫描上限。 */
        private int noticeBatchSize = 50;

        /** 单轮调度最大墙钟时间预算（毫秒）。 */
        private long runBudgetMs = 12000L;

        /** 扣款失败宽限期时长（小时，默认 72h = 3 天）。 */
        private int gracePeriodHours = 72;

        /** 宽限期内扣款重试间隔（小时，默认 12h = 每天 2 次）。 */
        private int retryIntervalHours = 12;

        /** 单周期最大扣款尝试总次数（含首次失败，默认 6 次）。 */
        private int maxRetryAttempts = 6;

        /** 单次付费租户通过同档续费开启自动续费的到期前允许天数（默认 7 天）。 */
        private int renewEarlyWindowDays = 7;

        /** 订阅通知幂等表终态保留天数（默认 180 天）。 */
        private int noticeRetentionDays = 180;

        /** 打开 Stripe Customer Portal 的租户级每分钟最大频次。 */
        private int portalStartsPerMinute = 10;
    }

    /** 各支付渠道配置集合。 */
    @Data
    public static class Providers {

        /** 支付宝电脑网站支付配置。 */
        private Alipay alipay = new Alipay();

        /** Stripe Checkout 支付配置。 */
        private Stripe stripe = new Stripe();
    }

    /** 支付宝配置项（线上/线下差异全部通过 gatewayUrl 与凭据环境变量区分）。 */
    @Data
    public static class Alipay {

        /** 是否开放支付宝下单。 */
        private boolean enabled = false;

        /** 是否开放支付宝月付自动续费签约（需企业账号具备商家扣款与对应单笔限额权限）。 */
        private boolean autoRenewEnabled = false;

        /** 支付宝 OpenAPI 网关地址。 */
        private String gatewayUrl = "https://openapi.alipay.com/gateway.do";

        /** 可选出站代理（支付宝 SDK 仅支持 HTTP 代理）。 */
        private String proxyUrl;

        /** 支付宝应用 APPID。 */
        private String appId;

        /** 商户应用 RSA2 私钥（PKCS8，仅后端环境变量注入）。 */
        @ToString.Exclude
        private String privateKey;

        /** 支付宝公钥（用于异步通知与应答 RSA2 验签）。 */
        @ToString.Exclude
        private String alipayPublicKey;

        /** 可选收款支付宝用户号 seller_id（配置后交易类回调强制核验，协议类回调按支付宝规范不含此字段）。 */
        private String sellerId;

        /** 支付宝商家扣款签约场景码（默认 INDUSTRY|SAAS）。 */
        private String signScene = "INDUSTRY|SAAS";

        /** 支付宝周期扣款产品码（默认 CYCLE_PAY_AUTH）。 */
        private String autoRenewProductCode = "CYCLE_PAY_AUTH";

        /** 支付宝个人签约产品码（默认 CYCLE_PAY_AUTH_P）。 */
        private String autoRenewPersonalProductCode = "CYCLE_PAY_AUTH_P";

        /** 计价货币编码（默认 CNY）。 */
        private String currency = "CNY";
    }

    /** Stripe 配置项（线上/线下差异全部通过 apiKey 与 webhookSecret 环境变量区分）。 */
    @Data
    public static class Stripe {

        /** 是否开放 Stripe 下单。 */
        private boolean enabled = false;

        /** 是否开放 Stripe 月付自动续费订阅。 */
        private boolean autoRenewEnabled = false;

        /** Stripe API 基础地址。 */
        private String apiBaseUrl = "https://api.stripe.com";

        /** 可选出站代理（支持 http/socks5）。 */
        private String proxyUrl;

        /** Stripe 服务端密钥（仅后端环境变量注入）。 */
        @ToString.Exclude
        private String apiKey;

        /** Stripe Webhook 端点签名密钥（仅后端环境变量注入）。 */
        @ToString.Exclude
        private String webhookSecret;

        /** 首月 88 折一次性 12% 折扣 Coupon ID（存在则校验参数复用，不存在则按固定 ID 幂等懒建）。 */
        private String firstMonthDiscountCouponId = "verse_auto_renew_12off_once";

        /** 计价货币编码（默认 USD）。 */
        private String currency = "USD";
    }
}
