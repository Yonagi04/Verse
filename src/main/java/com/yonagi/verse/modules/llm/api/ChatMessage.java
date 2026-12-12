package com.yonagi.verse.modules.llm.api;

/** 由服务端组装的可信纯文本聊天消息。 */
public record ChatMessage(String role, String content) { }
