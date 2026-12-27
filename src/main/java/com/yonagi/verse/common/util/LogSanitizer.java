package com.yonagi.verse.common.util;

/**
 * 日志字段注入防护工具，统一清洗外部输入中的换行符，防止伪造多行日志条目。
 */
public final class LogSanitizer {

    private LogSanitizer() {
    }

    /**
     * 将待写入日志的字符串中的回车与换行符替换为下划线；{@code null} 返回 {@code "null"}。
     *
     * @param value 原始日志字段值
     * @return 安全可记录的单行文本
     */
    public static String sanitize(String value) {
        if (value == null) {
            return "null";
        }
        return value.replace('\r', '_').replace('\n', '_');
    }
}
