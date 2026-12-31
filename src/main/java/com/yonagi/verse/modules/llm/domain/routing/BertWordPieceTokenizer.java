package com.yonagi.verse.modules.llm.domain.routing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 Java BERT WordPiece 分词器，严格对齐 HuggingFace {@code BertTokenizer}
 * （{@code do_lower_case=true}、{@code tokenize_chinese_chars=true}，适配 {@code BAAI/bge-small-zh-v1.5} 等 BERT 中文词表）。
 *
 * <p>核心不变量：</p>
 * <ul>
 *     <li>全流程按 Unicode {@code codePoint} 遍历，完整支持 Emoji 与 CJK 扩展 B~F 代理对；</li>
 *     <li>覆盖 BERT 官方 8 段 CJK 区间、ASCII 标点区（含 {@code $+<=>^|~}）与全部 Unicode {@code P*} 标点；</li>
 *     <li>非 CJK 片段执行 {@code Locale.ROOT} 小写化与 NFD 重音剥离；</li>
 *     <li>WordPiece 贪心最长 {@code ##} 匹配，单基础词超过 100 码点或任意子串失配时整词回退 {@code [UNK]}；</li>
 *     <li>提供标准头部截断 {@link #tokenizeHead} 与单次 Token 级 {@link #tokenizeHeadTail} 两种截断入口。</li>
 * </ul>
 */
public final class BertWordPieceTokenizer {

    private static final String CLS_TOKEN = "[CLS]";
    private static final String SEP_TOKEN = "[SEP]";
    private static final String UNK_TOKEN = "[UNK]";
    private static final int MAX_INPUT_CHARS_PER_WORD = 100;
    private static final int MIN_SEQ_LENGTH = 3;

    private final Map<String, Integer> vocab;
    private final int clsId;
    private final int sepId;
    private final int unkId;

    private BertWordPieceTokenizer(Map<String, Integer> vocab, int clsId, int sepId, int unkId) {
        this.vocab = Collections.unmodifiableMap(vocab);
        this.clsId = clsId;
        this.sepId = sepId;
        this.unkId = unkId;
    }

    /**
     * 从 UTF-8 {@code vocab.txt} 文件路径构造分词器（启动期强制校验必含 {@code [CLS]/[SEP]/[UNK]}）。
     */
    public static BertWordPieceTokenizer fromVocabFile(Path vocabFile) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(vocabFile, StandardCharsets.UTF_8)) {
            return fromReader(reader);
        }
    }

    /**
     * 从字符流读取 {@code vocab.txt} 构造分词器。
     */
    public static BertWordPieceTokenizer fromReader(Reader reader) throws IOException {
        List<String> lines = new ArrayList<>(22_000);
        BufferedReader buffered = reader instanceof BufferedReader br ? br : new BufferedReader(reader);
        String line;
        while ((line = buffered.readLine()) != null) {
            lines.add(line);
        }
        return fromVocabLines(lines);
    }

    /**
     * 从词表行列表构造分词器（行号即为 Token ID）。
     */
    public static BertWordPieceTokenizer fromVocabLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("BERT 词表不能为空");
        }
        Map<String, Integer> map = new HashMap<>((int) (lines.size() / 0.75F) + 1);
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (raw == null) {
                continue;
            }
            String token = raw;
            if (i == 0 && !token.isEmpty() && token.charAt(0) == '\uFEFF') {
                token = token.substring(1);
            }
            map.putIfAbsent(token, i);
        }
        Integer cls = map.get(CLS_TOKEN);
        Integer sep = map.get(SEP_TOKEN);
        Integer unk = map.get(UNK_TOKEN);
        if (cls == null || sep == null || unk == null) {
            throw new IllegalArgumentException("BERT 词表缺少必需特殊标记 [CLS] / [SEP] / [UNK]");
        }
        return new BertWordPieceTokenizer(map, cls, sep, unk);
    }

    /**
     * 返回词表大小。
     */
    public int vocabSize() {
        return vocab.size();
    }

    /**
     * 标准头部截断分词（与 HuggingFace {@code AutoTokenizer(..., truncation=True, max_length=maxSeqLength)} 严格一致）。
     */
    public TokenizedInput tokenizeHead(String text, int maxSeqLength) {
        int safeMax = Math.max(MIN_SEQ_LENGTH, maxSeqLength);
        int contentCap = safeMax - 2;
        List<Integer> ids = encodeContentIds(text, contentCap, false);
        return packWithSpecialTokens(ids);
    }

    /**
     * 单次 Token 级 Head+Tail 窗口截断（保留开头背景 {@code headTokens} 与结尾核心问句 {@code tailTokens}，避免双重截断丢尾句）。
     */
    public TokenizedInput tokenizeHeadTail(String text, int maxSeqLength, int headTokens) {
        int safeMax = Math.max(MIN_SEQ_LENGTH, maxSeqLength);
        int contentCap = safeMax - 2;
        List<Integer> allIds = encodeContentIds(text, Integer.MAX_VALUE, true);
        if (allIds.size() <= contentCap) {
            return packWithSpecialTokens(allIds);
        }
        int safeHead = Math.max(1, Math.min(headTokens, contentCap - 1));
        int tailCount = contentCap - safeHead;
        List<Integer> merged = new ArrayList<>(contentCap);
        for (int i = 0; i < safeHead; i++) {
            merged.add(allIds.get(i));
        }
        int tailStart = allIds.size() - tailCount;
        for (int i = tailStart; i < allIds.size(); i++) {
            merged.add(allIds.get(i));
        }
        return packWithSpecialTokens(merged);
    }

    private List<Integer> encodeContentIds(String text, int hardLimit, boolean fullScan) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> basicTokens = basicTokenize(text);
        List<Integer> ids = new ArrayList<>(Math.min(basicTokens.size() + 8, 512));
        for (String basic : basicTokens) {
            wordPieceEncode(basic, ids, fullScan ? Integer.MAX_VALUE : hardLimit);
            if (!fullScan && ids.size() >= hardLimit) {
                break;
            }
        }
        return ids;
    }

    private TokenizedInput packWithSpecialTokens(List<Integer> contentIds) {
        int len = contentIds.size() + 2;
        long[] inputIds = new long[len];
        long[] attentionMask = new long[len];
        long[] tokenTypeIds = new long[len];
        inputIds[0] = clsId;
        attentionMask[0] = 1L;
        for (int i = 0; i < contentIds.size(); i++) {
            inputIds[i + 1] = contentIds.get(i);
            attentionMask[i + 1] = 1L;
        }
        inputIds[len - 1] = sepId;
        attentionMask[len - 1] = 1L;
        return new TokenizedInput(inputIds, attentionMask, tokenTypeIds);
    }

    private List<String> basicTokenize(String text) {
        // 1) 清洗控制字符 + 2) CJK 8 段区间补空格
        StringBuilder cleaned = new StringBuilder(text.length() + 32);
        int i = 0;
        int len = text.length();
        while (i < len) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0 || cp == 0xFFFD || isControl(cp)) {
                continue;
            }
            if (isWhitespace(cp)) {
                cleaned.append(' ');
            } else if (isChineseChar(cp)) {
                cleaned.append(' ');
                cleaned.appendCodePoint(cp);
                cleaned.append(' ');
            } else {
                cleaned.appendCodePoint(cp);
            }
        }

        // 3) 按空白分词 -> 对非 CJK 执行小写化与 NFD 去重音 -> 标点独立切分
        List<String> output = new ArrayList<>();
        int idx = 0;
        int cLen = cleaned.length();
        while (idx < cLen) {
            while (idx < cLen && cleaned.charAt(idx) == ' ') {
                idx++;
            }
            if (idx >= cLen) {
                break;
            }
            int start = idx;
            while (idx < cLen && cleaned.charAt(idx) != ' ') {
                idx++;
            }
            String token = cleaned.substring(start, idx);
            if (token.codePointCount(0, token.length()) == 1 && isChineseChar(token.codePointAt(0))) {
                output.add(token);
            } else {
                String normalized = stripAccents(token.toLowerCase(Locale.ROOT));
                splitOnPunctuation(normalized, output);
            }
        }
        return output;
    }

    private void wordPieceEncode(String word, List<Integer> output, int limit) {
        if (word.isEmpty() || output.size() >= limit) {
            return;
        }
        int cpCount = word.codePointCount(0, word.length());
        if (cpCount > MAX_INPUT_CHARS_PER_WORD) {
            output.add(unkId);
            return;
        }
        // 将码点边界预存数组，确保贪心最长子词切分在代理对上零错位。
        int[] offsets = new int[cpCount + 1];
        int pos = 0;
        for (int k = 0; k < cpCount; k++) {
            offsets[k] = pos;
            pos += Character.charCount(word.codePointAt(pos));
        }
        offsets[cpCount] = pos;

        List<Integer> subIds = new ArrayList<>(4);
        int start = 0;
        while (start < cpCount) {
            int end = cpCount;
            Integer matchedId = null;
            while (start < end) {
                String piece = word.substring(offsets[start], offsets[end]);
                if (start > 0) {
                    piece = "##" + piece;
                }
                Integer found = vocab.get(piece);
                if (found != null) {
                    matchedId = found;
                    break;
                }
                end--;
            }
            if (matchedId == null) {
                // 任一子词无法匹配时整词回退 [UNK]（严格对齐 BERT WordpieceTokenizer）。
                output.add(unkId);
                return;
            }
            subIds.add(matchedId);
            start = end;
        }
        for (Integer id : subIds) {
            if (output.size() >= limit) {
                return;
            }
            output.add(id);
        }
    }

    private static String stripAccents(String text) {
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        int i = 0;
        int len = decomposed.length();
        while (i < len) {
            int cp = decomposed.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) != Character.NON_SPACING_MARK) {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    private static void splitOnPunctuation(String token, List<String> output) {
        StringBuilder current = new StringBuilder();
        int i = 0;
        int len = token.length();
        while (i < len) {
            int cp = token.codePointAt(i);
            i += Character.charCount(cp);
            if (isPunctuation(cp)) {
                if (!current.isEmpty()) {
                    output.add(current.toString());
                    current.setLength(0);
                }
                output.add(new String(Character.toChars(cp)));
            } else {
                current.appendCodePoint(cp);
            }
        }
        if (!current.isEmpty()) {
            output.add(current.toString());
        }
    }

    private static boolean isWhitespace(int cp) {
        if (cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r') {
            return true;
        }
        return Character.getType(cp) == Character.SPACE_SEPARATOR;
    }

    private static boolean isControl(int cp) {
        if (cp == '\t' || cp == '\n' || cp == '\r') {
            return false;
        }
        int type = Character.getType(cp);
        return type == Character.CONTROL || type == Character.FORMAT;
    }

    private static boolean isPunctuation(int cp) {
        // BERT 官方规则：ASCII 符号区（含 $+<=>^|~）全部按标点切分，叠加 Unicode P* 标点类别。
        if ((cp >= 33 && cp <= 47)
                || (cp >= 58 && cp <= 64)
                || (cp >= 91 && cp <= 96)
                || (cp >= 123 && cp <= 126)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.DASH_PUNCTUATION
                || type == Character.START_PUNCTUATION
                || type == Character.END_PUNCTUATION
                || type == Character.CONNECTOR_PUNCTUATION
                || type == Character.OTHER_PUNCTUATION
                || type == Character.INITIAL_QUOTE_PUNCTUATION
                || type == Character.FINAL_QUOTE_PUNCTUATION;
    }

    private static boolean isChineseChar(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF)
                || (cp >= 0x3400 && cp <= 0x4DBF)
                || (cp >= 0x20000 && cp <= 0x2A6DF)
                || (cp >= 0x2A700 && cp <= 0x2B73F)
                || (cp >= 0x2B740 && cp <= 0x2B81F)
                || (cp >= 0x2B820 && cp <= 0x2CEAF)
                || (cp >= 0xF900 && cp <= 0xFAFF)
                || (cp >= 0x2F800 && cp <= 0x2FA1F);
    }

    /** 供 ONNX Runtime 输入张量使用的分词结果。 */
    public record TokenizedInput(
            /** Token ID 序列（首尾含 [CLS]/[SEP]）。 */
            long[] inputIds,
            /** 注意力掩码（有效位置为 1）。 */
            long[] attentionMask,
            /** 句段类型 ID（单句全 0）。 */
            long[] tokenTypeIds) {
    }
}
