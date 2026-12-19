package com.yonagi.verse.modules.billing.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 有界 HTTP 请求体读取工具（流读取阶段硬截断字节上限，防止恶意超大报文引发堆内存 OOM）。
 */
public final class BoundedRequestBodyReader {

    private static final int BUFFER_SIZE = 4096;

    private BoundedRequestBodyReader() {
    }

    /**
     * 最多从输入流读取 {@code maxBytes + 1} 字节；若超出上限立即中止读取并抛出 {@link PayloadTooLargeException}。
     *
     * @param inputStream 请求原始输入流
     * @param maxBytes    允许的最大字节数
     * @return 原始请求体字节数组
     * @throws IOException 读取流失败
     */
    public static byte[] readBounded(InputStream inputStream, int maxBytes) throws IOException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes 必须为正整数");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, BUFFER_SIZE));
        byte[] buffer = new byte[BUFFER_SIZE];
        int total = 0;
        int read;
        while ((read = inputStream.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PayloadTooLargeException(maxBytes);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /** 原始请求体超过硬上限异常（映射为 HTTP 413）。 */
    public static final class PayloadTooLargeException extends RuntimeException {

        private final int maxBytes;

        public PayloadTooLargeException(int maxBytes) {
            super("Webhook payload exceeds limit: " + maxBytes);
            this.maxBytes = maxBytes;
        }

        /** 返回配置的字节上限。 */
        public int maxBytes() {
            return maxBytes;
        }
    }
}
