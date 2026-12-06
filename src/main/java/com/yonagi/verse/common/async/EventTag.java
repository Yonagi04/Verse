package com.yonagi.verse.common.async;

/**
 * 事件 tag 常量。单 topic（verse-event）+ tag 区分事件类型，
 * 新增事件类型 = 新增 tag + 事件 DTO + handler，无需新建 topic / consumer group。
 *
 * @author Yonagi
 */
public final class EventTag {

    public static final String NOTIFICATION = "NOTIFICATION";
    public static final String LOGIN_LOG = "LOGIN_LOG";
    public static final String COUNTER = "COUNTER";
    public static final String TOKEN_USAGE = "TOKEN_USAGE";
    public static final String LLM_AUDIT = "LLM_AUDIT";
    public static final String TENANT_ACTIVITY = "TENANT_ACTIVITY";
    public static final String USER_CLOSED = "USER_CLOSED";

    private EventTag() {
    }
    public static final String COST_ALERT = "COST_ALERT";
    public static final String LLM_COST_ALERT = "LLM_COST_ALERT";
    public static final String COST_RECONCILIATION = "COST_RECONCILIATION";
}
