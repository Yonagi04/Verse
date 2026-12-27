package com.yonagi.verse.modules.llm.domain.routing;

import java.util.regex.Pattern;

/**
 * 平台内置先验模型知识库单条匹配规则（预编译正则防热路径重复编译）。
 */
public record ModelCatalogEntry(
        /** 供应商匹配正则（预编译、忽略大小写）。 */
        Pattern providerPattern,
        /** 上游模型名匹配正则（预编译、忽略大小写）。 */
        Pattern modelPattern,
        /** 先验能力档位（1~4）。 */
        int tier,
        /** 先验通用能力分（0~100）。 */
        int generalScore,
        /** 先验推理能力分（0~100）。 */
        int reasoningScore,
        /** 先验代码能力分（0~100）。 */
        int codingScore,
        /** 先验速度参考分（0~100）。 */
        int speedScore
) {
}
