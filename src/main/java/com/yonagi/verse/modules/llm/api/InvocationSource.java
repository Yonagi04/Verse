package com.yonagi.verse.modules.llm.api;

/** 模型调用来源只能由服务端选择。 */
public enum InvocationSource {
    API_KEY, PLAYGROUND
}
