package com.yonagi.verse.modules.llm.api;

/** 客户端公开的模型操作。 */
public enum ModelOperation {
    CHAT_COMPLETIONS, RESPONSES, EMBEDDINGS, RERANK,
    IMAGE_GENERATION, TRANSCRIPTION, SPEECH
}
