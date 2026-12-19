package com.yonagi.verse.modules.billing.domain.gateway;

/**
 * 渠道主动关单结果三态枚举。
 */
public enum GatewayCloseOutcome {

    /** 渠道确认已关闭既有交易或已作废收银台会话（后续旧链接无法继续付款）。 */
    CLOSED_CONFIRMED,

    /** 渠道返回交易尚未创建（如支付宝买家未登录前返回 ACQ.TRADE_NOT_EXIST），旧链接在到期前仍存在迟到付款风险。 */
    NOT_FOUND_ON_PROVIDER,

    /** 关单调用被拒绝或发生状态冲突/网络异常，需二次查单核实是否已被支付。 */
    FAILED
}
