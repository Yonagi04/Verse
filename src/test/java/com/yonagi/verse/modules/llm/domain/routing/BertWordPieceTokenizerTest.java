package com.yonagi.verse.modules.llm.domain.routing;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BertWordPieceTokenizerTest {

    private static BertWordPieceTokenizer sampleTokenizer() {
        return BertWordPieceTokenizer.fromVocabLines(List.of(
                "[PAD]",      // 0
                "[UNK]",      // 1
                "[CLS]",      // 2
                "[SEP]",      // 3
                "你",         // 4
                "好",         // 5
                "世",         // 6
                "界",         // 7
                "cafe",       // 8
                "play",       // 9
                "##ing",      // 10
                "##s",        // 11
                "$",          // 12
                "+",          // 13
                "=",          // 14
                "?",          // 15
                "，",         // 16
                "中",         // 17
                "尾",         // 18
                "句"          // 19
        ));
    }

    @Test
    void rejectsVocabMissingRequiredSpecialTokens() {
        assertThrows(IllegalArgumentException.class,
                () -> BertWordPieceTokenizer.fromVocabLines(List.of("[PAD]", "[CLS]", "[SEP]")));
    }

    @Test
    void tokenizesChineseEnglishSubwordsAccentsAsciiSymbolsAndSurrogatePairs() {
        BertWordPieceTokenizer tokenizer = sampleTokenizer();
        // 含中文、大小写+NFD重音 Café、WordPiece 子词 playings、BERT ASCII 符号 $+=、Emoji 代理对 🚀 与未知词
        String input = "你好，Café playings $+= 🚀 zzz";
        BertWordPieceTokenizer.TokenizedInput out = tokenizer.tokenizeHead(input, 32);

        // [CLS]=2, 你=4, 好=5, ，=16, cafe=8, play=9, ##ing=10, ##s=11, $=12, +=13, ==14, 🚀->[UNK]=1, zzz->[UNK]=1, [SEP]=3
        assertArrayEquals(new long[]{2, 4, 5, 16, 8, 9, 10, 11, 12, 13, 14, 1, 1, 3}, out.inputIds());
        assertEquals(out.inputIds().length, out.attentionMask().length);
        assertEquals(out.inputIds().length, out.tokenTypeIds().length);
        for (long m : out.attentionMask()) {
            assertEquals(1L, m);
        }
        for (long t : out.tokenTypeIds()) {
            assertEquals(0L, t);
        }
    }

    @Test
    void fallsBackWholeWordToUnkWhenTailSubwordMissingOrExceeds100Chars() {
        BertWordPieceTokenizer tokenizer = sampleTokenizer();
        // "playxyz" 前缀 "play" 在词表中，但 "##xyz" 不在 -> 必须整词回退 [UNK]=1 而非保留 "play"
        BertWordPieceTokenizer.TokenizedInput partialMiss = tokenizer.tokenizeHead("playxyz", 16);
        assertArrayEquals(new long[]{2, 1, 3}, partialMiss.inputIds());

        // 超 100 字符词整词回退 [UNK]
        String over100 = "a".repeat(105);
        BertWordPieceTokenizer.TokenizedInput longWord = tokenizer.tokenizeHead(over100, 16);
        assertArrayEquals(new long[]{2, 1, 3}, longWord.inputIds());
    }

    @Test
    void tokenizeHeadTailPreservesBothOpeningContextAndClosingQuestionInsideBudget() {
        BertWordPieceTokenizer tokenizer = sampleTokenizer();
        // 构造 20 个内容 Token：开头 "你好" + 中间 16 个 "中" + 结尾 "尾句"
        String text = "你好" + "中".repeat(16) + "尾句";
        // maxSeqLength = 8 -> 最多 6 个内容 Token（headTokens=4, tailTokens=2）
        BertWordPieceTokenizer.TokenizedInput ht = tokenizer.tokenizeHeadTail(text, 8, 4);

        assertEquals(8, ht.inputIds().length);
        // [CLS]=2, 头 4 个 (你=4, 好=5, 中=17, 中=17), 尾 2 个 (尾=18, 句=19), [SEP]=3
        assertArrayEquals(new long[]{2, 4, 5, 17, 17, 18, 19, 3}, ht.inputIds());

        // 对比 tokenizeHead(8) 则仅保留头部 6 个（不含尾句）
        BertWordPieceTokenizer.TokenizedInput headOnly = tokenizer.tokenizeHead(text, 8);
        assertArrayEquals(new long[]{2, 4, 5, 17, 17, 17, 17, 3}, headOnly.inputIds());
        assertTrue(headOnly.inputIds()[6] == 17L);
    }
}
